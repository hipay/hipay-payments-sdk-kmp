// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.authorization

import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.core.HiPayException
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** How long an authorization is polled at most, from the moment it was recorded — ten minutes. */
internal const val AUTHORIZATION_POLL_CAP_MILLIS: Long = 10L * 60 * 1000

/** The wait before each of an order's reads: 5 s, 10 s, 20 s, then 30 s. */
internal fun authorizationPollDelayMillis(beat: Int): Long = when (beat) {
    0 -> 5_000L
    1 -> 10_000L
    2 -> 20_000L
    else -> 30_000L
}

/**
 * Follows the authorizations one card controller placed, until the host's backend captures or
 * cancels them. The only place the polling rules live; the controllers only forward to it.
 *
 * Reads go through [refresh], which owns the store write and its terminal rule: it returns null only
 * when the entry is positively gone, and throws when the store cannot answer. This class never
 * writes. The signature is kept in memory only.
 *
 * Each order has its own schedule. It stops being polled when its entry is resolved, when it is gone
 * (acknowledged), when a read is refused with HTTP 401, or once [AUTHORIZATION_POLL_CAP_MILLIS] have
 * passed since it was recorded. Any other failure is retried on its next beat. An entry left open is
 * closed by `acknowledge()` or by the store's lifetime. [acknowledged] and [refreshNow] keep the list
 * in step with the controller's own `acknowledge()` and `refresh()`.
 */
@HiPayInternalApi
@HiPayExperimentalApi
public class AuthorizationPoller(
    private val refresh: suspend (orderId: String, signature: String?) -> HiPayPendingPayment?,
    private val now: () -> Long = ::epochMillis,
) {
    private class Tracked(
        val registration: Any,
        val signature: String?,
        val snapshot: HiPayPendingPayment,
        val done: Boolean,
        val beat: Int,
        val nextAt: Long,
    ) {
        val polling: Boolean get() = !done

        fun copy(
            snapshot: HiPayPendingPayment = this.snapshot,
            done: Boolean = this.done,
            beat: Int = this.beat,
            nextAt: Long = this.nextAt,
        ) = Tracked(registration, signature, snapshot, done, beat, nextAt)
    }

    // The single state holder: the public list is derived from it, never written on its own.
    private val state = MutableStateFlow<List<Tracked>>(emptyList())
    private val runLock = Mutex()

    /** The authorizations placed through this poller's controller, newest first. */
    public val authorizations: StateFlow<List<HiPayPendingPayment>> = state
        .map { list -> list.map { it.snapshot } }
        .stateIn(CoroutineScope(Dispatchers.Unconfined), SharingStarted.Eagerly, emptyList())

    /**
     * Starts following [orderId], read with [signature]. [snapshot] is its recorded entry; when the
     * store has none, one is built from [amount] and [currency], recorded now.
     */
    public fun register(
        orderId: String,
        signature: String?,
        amount: String,
        currency: String,
        snapshot: HiPayPendingPayment?,
    ) {
        val current = now()
        val entry = snapshot ?: HiPayPendingPayment(
            orderId = orderId,
            lastState = TransactionState.PENDING,
            amount = amount,
            currency = currency,
            createdAt = current,
            referenceKnown = false,
            status = null,
            isOpen = true,
            isAuthorization = true,
        )
        val tracked = Tracked(Any(), signature, entry, !entry.isOpen, 0, current + authorizationPollDelayMillis(0))
        state.update { list -> listOf(tracked) + list.filterNot { it.snapshot.orderId == orderId } }
    }

    /**
     * Polls until cancelled, idle while nothing is left to follow. Single-flight: a second call waits
     * for the running one to end, then takes over. Every order's backoff restarts on each run.
     */
    public suspend fun run(): Unit = runLock.withLock {
        val start = now()
        state.update { list ->
            list.map { if (it.polling) it.copy(beat = 0, nextAt = start + authorizationPollDelayMillis(0)) else it }
        }
        while (true) {
            val seen = state.value
            val due = seen.filter { it.polling }.minOfOrNull { it.nextAt }
            val wait = due?.let { it - now() }
            when {
                wait == null -> state.first { it !== seen }
                wait > 0 -> withTimeoutOrNull(wait) { state.first { it !== seen } }
                else -> seen.filter { it.polling && it.nextAt <= now() }.forEach { poll(it) }
            }
        }
    }

    /** Drops [orderId] from the list, once its store entry has been acknowledged. */
    public fun acknowledged(orderId: String) {
        state.update { list -> list.filterNot { it.snapshot.orderId == orderId } }
    }

    /**
     * Reads [orderId] now, with the signature kept from its registration, and updates the list at once.
     * Null for an order this poller does not follow, or one whose entry is gone (then dropped). A
     * resolved answer stops its polling; an open one never revives an order the cap or a 401 stopped.
     * Read failures are thrown, not retried.
     */
    public suspend fun refreshNow(orderId: String): HiPayPendingPayment? {
        val entry = state.value.firstOrNull { it.snapshot.orderId == orderId } ?: return null
        val refreshed = refresh(orderId, entry.signature)
        if (refreshed == null) {
            state.update { list -> list.filterNot { it.registration === entry.registration } }
        } else {
            replace(entry) { it.copy(snapshot = refreshed, done = it.done || !refreshed.isOpen) }
        }
        return refreshed
    }

    private suspend fun poll(entry: Tracked) {
        if (now() - entry.snapshot.createdAt >= AUTHORIZATION_POLL_CAP_MILLIS) {
            replace(entry) { it.copy(done = true) }
            return
        }
        val refreshed = try {
            refresh(entry.snapshot.orderId, entry.signature)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HiPayException) {
            // The signature will not become valid by asking again.
            if (e.httpStatus == 401) replace(entry) { it.copy(done = true) } else reschedule(entry)
            return
        } catch (_: Exception) {
            reschedule(entry)
            return
        }
        if (refreshed == null) {
            state.update { list -> list.filterNot { it.registration === entry.registration } }
        } else {
            replace(entry) { it.copy(snapshot = refreshed, done = !refreshed.isOpen).next() }
        }
    }

    private fun reschedule(entry: Tracked) = replace(entry) { it.next() }

    private fun Tracked.next() = copy(beat = beat + 1, nextAt = now() + authorizationPollDelayMillis(beat + 1))

    // Matched on the registration, so a result never overwrites an order registered again meanwhile.
    private fun replace(entry: Tracked, transform: (Tracked) -> Tracked) =
        state.update { list -> list.map { if (it.registration === entry.registration) transform(it) else it } }
}

@OptIn(ExperimentalTime::class)
private fun epochMillis(): Long = Clock.System.now().toEpochMilliseconds()
