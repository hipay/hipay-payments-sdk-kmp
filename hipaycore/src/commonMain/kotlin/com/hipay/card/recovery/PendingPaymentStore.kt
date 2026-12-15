// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.recovery

import com.hipay.card.store.RawSecureStore
import com.hipay.card.store.StrictRawSecureStore
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.gateway.model.TransactionState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Bumped only on a breaking envelope change; an unknown version reads as an empty store. */
internal const val PENDING_PAYMENTS_VERSION = 1

/**
 * How many entries are kept at most, oldest evicted first.
 *
 * The whole envelope is read, rewritten and re-encrypted on every payment, so an unbounded list would
 * put a growing cost on the payment path — and a host free to lengthen the lifetimes is free to make
 * that list large. Fifty leaves ample room for anything a payer does in one lifetime while keeping the
 * blob small; the saved-card store caps itself for the same reason.
 */
internal const val MAX_PENDING_PAYMENTS = 50

/**
 * What a launched payment leaves behind. No PAN, no CVV, no card token, and no HS signature: the
 * absence of a token is not only data minimisation, it makes replaying the payment structurally
 * impossible from this store.
 */
@Serializable
internal class StoredPendingPayment(
    val orderId: String,
    val reference: String? = null,
    val amount: String,
    val currency: String,
    val state: String,
    val createdAt: Long,
    val resolvedAt: Long? = null,
    // Defaulted so an envelope written before these fields existed still decodes.
    val status: String? = null,
    val authorization: Boolean = false,
)

@Serializable
internal class PendingPaymentsEnvelope(
    val version: Int = PENDING_PAYMENTS_VERSION,
    val payments: List<StoredPendingPayment> = emptyList(),
)

// Strict on purpose, like the saved-card envelope: this store owns its shape, so an unexpected one is
// corruption. `encodeDefaults` is NOT optional here — without it the version equals its default and is
// dropped from the blob, so a future reader would take an old envelope for one of its own and the
// version gate below would never fire. Resolved through a getter to dodge the release-framework
// file-initializer issue that left a file-level `val` null when reached through the ObjC bridge.
private inline val storeJson: Json get() = Json { encodeDefaults = true }

/**
 * Remembers what was launched, so an interrupted payment can be found again.
 *
 * Read-only recovery: it records and it reads, it never re-submits an order — which is why it holds
 * no card token. An entry survives its own resolution and stays until the host acknowledges it or its
 * lifetime runs out: deleting on resolution would lose exactly the case this exists for, a host that
 * dies between receiving the outcome and recording it.
 *
 * Fail-soft throughout, like the saved-card store: a storage or parse failure reads as "nothing
 * pending" and never throws, because a recovery convenience must not be able to break a payment.
 *
 * Safe to use from several instances at once: every entry point takes [withPendingPaymentLock], so a
 * payment writing its outcome and a host reading the list cannot lose each other's update. Still call
 * it off the main thread — platform secure storage does blocking I/O.
 *
 * @param raw the platform secure-storage primitive, the same one the saved-card store uses.
 * @param now epoch milliseconds, injected so the core carries no date dependency.
 * @param pendingTtlMillis how long an unanswered payment is kept.
 * @param resolvedTtlMillis how long a terminal payment is kept after it resolved.
 */
public class PendingPaymentStore(
    private val raw: RawSecureStore,
    private val now: () -> Long,
    private val pendingTtlMillis: Long = DEFAULT_PENDING_PAYMENT_TTL_MILLIS,
    private val resolvedTtlMillis: Long = DEFAULT_RESOLVED_PAYMENT_TTL_MILLIS,
) {

    /**
     * Everything this device launched and the host has not acknowledged, newest first, expired
     * entries already dropped. A terminal payment is still listed — that is the point: after a
     * process death the host has no other way to learn the outcome it missed.
     */
    public fun unresolvedPayments(): List<HiPayPendingPayment> = withPendingPaymentLock {
        // Under the lock like the mutators: reading prunes expired entries, which writes.
        load().payments.sortedByDescending { it.createdAt }.map { it.toPublic() }
    }

    /** Drops the entry for [orderId]. Returns whether anything was removed. */
    public fun acknowledge(orderId: String): Boolean = withPendingPaymentLock {
        val env = load()
        val kept = env.payments.filterNot { it.orderId == orderId }
        if (kept.size == env.payments.size) return@withPendingPaymentLock false
        persist(PendingPaymentsEnvelope(payments = kept))
    }

    /** Whether an entry is kept for [orderId], open or not. */
    @HiPayInternalApi
    public fun contains(orderId: String): Boolean = withPendingPaymentLock {
        load().payments.any { it.orderId == orderId }
    }

    /** The stored reference for [orderId], or null when the order was never answered. */
    internal fun referenceFor(orderId: String): String? = withPendingPaymentLock {
        load().payments.firstOrNull { it.orderId == orderId }?.reference
    }

    /**
     * Records a payment about to be submitted, before the order leaves the device — the window where
     * a crash would otherwise leave nothing at all. Replaces any entry with the same [orderId]: the
     * gateway refuses a duplicate order id, so a repeat can only be a retry of the same payment.
     *
     * The SDK's own payment paths call this; a host only needs it when it builds and submits orders
     * itself rather than through a [com.hipay.core.gateway.GatewayClient] given this store.
     *
     * Past [MAX_PENDING_PAYMENTS] the oldest entry goes: a payment the host never came back for is
     * worth less than the one being made now.
     */
    @OptIn(HiPayInternalApi::class)
    public fun record(orderId: String, amount: String, currency: String): Boolean =
        record(orderId, amount, currency, authorization = false)

    /**
     * The same, for an order whose [authorization] the host captures itself: such an entry stays open
     * after the gateway answers it, until the capture or the cancellation is seen — see [complete].
     * An authorization keeps the entry already kept for its [orderId]: the gateway refuses the reused
     * id, and the earlier order is the one to follow.
     */
    @HiPayInternalApi
    public fun record(orderId: String, amount: String, currency: String, authorization: Boolean): Boolean =
        withPendingPaymentLock {
            val env = load()
            if (authorization && env.payments.any { it.orderId == orderId }) return@withPendingPaymentLock true
            val entry = StoredPendingPayment(
                orderId = orderId,
                amount = amount,
                currency = currency,
                state = TransactionState.PENDING.name,
                createdAt = now(),
                authorization = authorization,
            )
            val kept = (env.payments.filterNot { it.orderId == orderId } + entry)
                .sortedByDescending { it.createdAt }
                .take(MAX_PENDING_PAYMENTS)
            persist(PendingPaymentsEnvelope(payments = kept))
        }

    /**
     * Completes the entry once the order has been answered: the reference arrives here and nowhere
     * else. Silently does nothing for an unknown [orderId] — a payment the store never saw is not an
     * error, only one it cannot help with.
     */
    @OptIn(HiPayInternalApi::class)
    public fun complete(orderId: String, reference: String?, state: TransactionState): Boolean =
        complete(orderId, reference, state, status = null)

    /**
     * The same, with the gateway [status] the answer carried. Whether the entry is resolved is decided
     * here and nowhere else, by [isResolvedBy], on every path that writes an outcome.
     */
    @HiPayInternalApi
    public fun complete(orderId: String, reference: String?, state: TransactionState, status: String?): Boolean =
        withPendingPaymentLock {
            val env = load()
            val existing = env.payments.firstOrNull { it.orderId == orderId }
                ?: return@withPendingPaymentLock false
            // An answer without a status never erases the one already known.
            val knownStatus = status ?: existing.status
            val resolves = existing.isResolvedBy(state, knownStatus)
            // Monotonic: a stale open answer arriving after a terminal one only brings its reference.
            val stale = existing.resolvedAt != null && !resolves
            val updated = StoredPendingPayment(
                orderId = existing.orderId,
                reference = reference ?: existing.reference,
                amount = existing.amount,
                currency = existing.currency,
                state = if (stale) existing.state else state.name,
                createdAt = existing.createdAt,
                resolvedAt = if (stale) existing.resolvedAt else if (resolves) now() else null,
                status = if (stale) existing.status else knownStatus,
                authorization = existing.authorization,
            )
            persist(
                PendingPaymentsEnvelope(payments = env.payments.filterNot { it.orderId == orderId } + updated),
            )
        }

    // --- persistence ---

    /**
     * As [unresolvedPayments], but storage that cannot be read throws instead of reading as empty, so
     * "no such entry" is never inferred from a failure. A corrupt blob still reads as empty.
     */
    internal fun unresolvedPaymentsOrThrow(): List<HiPayPendingPayment> = withPendingPaymentLock {
        load(strict = true).payments.sortedByDescending { it.createdAt }.map { it.toPublic() }
    }

    @OptIn(HiPayInternalApi::class)
    private fun load(strict: Boolean = false): PendingPaymentsEnvelope {
        val blob = when {
            !strict -> runCatching { raw.read() }.getOrNull()
            raw is StrictRawSecureStore -> raw.readOrThrow()
            else -> raw.read()
        } ?: return PendingPaymentsEnvelope()
        val env = runCatching { storeJson.decodeFromString(PendingPaymentsEnvelope.serializer(), blob) }
            .getOrNull() ?: return PendingPaymentsEnvelope()
        if (env.version != PENDING_PAYMENTS_VERSION) return PendingPaymentsEnvelope()
        val live = env.payments.filterNot { it.isExpired() }
        if (live.size == env.payments.size) return env
        val pruned = PendingPaymentsEnvelope(payments = live)
        persist(pruned)
        return pruned
    }

    private fun persist(env: PendingPaymentsEnvelope): Boolean =
        runCatching { raw.write(storeJson.encodeToString(PendingPaymentsEnvelope.serializer(), env)) }.isSuccess

    private fun StoredPendingPayment.isExpired(): Boolean {
        val current = now()
        val resolved = resolvedAt
        // A clock that moved backwards must never destroy an entry the host has not seen.
        if (current < createdAt) return false
        return if (resolved != null) current - resolved >= resolvedTtlMillis
        else current - createdAt >= pendingTtlMillis
    }
}

/**
 * The one terminal rule. A sale is resolved by any terminal state. An authorization stays open by
 * allow-list — still pending, or authorized and not yet captured (116), under review (112), awaiting
 * authentication (142) or with a capture requested and not yet confirmed (117) — because the host's
 * backend, not this device, finishes it. A completed authorization with no known status stays open
 * too: nothing proves it was captured.
 */
private fun StoredPendingPayment.isResolvedBy(state: TransactionState, status: String?): Boolean {
    if (!authorization) return state.isTerminal()
    val open = state == TransactionState.PENDING || state == TransactionState.FORWARDING ||
        (state == TransactionState.COMPLETED && (status == null || status in OPEN_AUTHORIZATION_STATUSES))
    return !open
}

private val OPEN_AUTHORIZATION_STATUSES = setOf("116", "112", "142", "117")

private fun StoredPendingPayment.toPublic() = HiPayPendingPayment(
    orderId = orderId,
    lastState = TransactionState.fromWire(state),
    amount = amount,
    currency = currency,
    createdAt = createdAt,
    referenceKnown = reference != null,
    status = status,
    isOpen = resolvedAt == null,
    isAuthorization = authorization,
)
