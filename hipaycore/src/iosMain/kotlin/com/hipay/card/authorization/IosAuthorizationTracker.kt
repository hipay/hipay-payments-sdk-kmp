// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.authorization

import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.card.recovery.PendingPaymentResolver
import com.hipay.card.recovery.PendingPaymentStore
import com.hipay.card.recovery.authorizationNotRecorded
import com.hipay.core.HiPayConfig
import com.hipay.core.monitoring.HiPayInternalApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The authorization follow-up of the Swift card controller: the shared [AuthorizationPoller], reading
 * through the recovery resolver with the store I/O off the main thread. Swift can neither hand a
 * suspend read in nor cancel a Kotlin coroutine, so the polling and the list observation run in this
 * tracker's own scope, each stopped through the [AuthorizationTracking] it returns.
 *
 * Call every member from the main thread.
 */
@HiPayInternalApi
public class IosAuthorizationTracker(config: HiPayConfig, private val store: PendingPaymentStore) {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val storeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val resolver = PendingPaymentResolver(config, store)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Orders the store never recorded: it cannot answer for them, so their read throws.
    private val unrecorded = MutableStateFlow<Set<String>>(emptySet())

    private val poller = AuthorizationPoller(refresh = { orderId, signature -> read(orderId, signature) })

    private suspend fun read(orderId: String, signature: String?): HiPayPendingPayment? {
        if (orderId in unrecorded.value) throw authorizationNotRecorded()
        return withContext(storeDispatcher) { resolver.refreshTracked(orderId, signature) }
    }

    /** The authorizations registered here, newest first. */
    public fun authorizations(): List<HiPayPendingPayment> = poller.authorizations.value

    /**
     * Follows [orderId], read with [signature], from the entry the store recorded for it. An order the
     * store positively never recorded is listed, but its read throws; one the store could not answer
     * for is read as usual.
     */
    @Throws(Exception::class)
    public suspend fun register(orderId: String, signature: String?, amount: String, currency: String) {
        val snapshot = try {
            withContext(storeDispatcher) { store.unresolvedPaymentsOrThrow().firstOrNull { it.orderId == orderId } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The store could not answer: whether it recorded the order is unknown, so its reads retry.
            poller.register(orderId, signature, amount, currency, snapshot = null)
            return
        }
        unrecorded.update { if (snapshot == null) it + orderId else it - orderId }
        poller.register(orderId, signature, amount, currency, snapshot)
    }

    /** Calls [onChange] on the main thread with the list now and on every change, until cancelled. */
    public fun observe(onChange: (List<HiPayPendingPayment>) -> Unit): AuthorizationTracking =
        AuthorizationTracking(scope.launch { poller.authorizations.collect { onChange(it) } })

    /** Polls until cancelled, then calls [onEnd]. Single-flight: a second one waits for the first. */
    public fun startPolling(onEnd: () -> Unit): AuthorizationTracking {
        val job = scope.launch { poller.run() }
        job.invokeOnCompletion { onEnd() }
        return AuthorizationTracking(job)
    }

    /** Reads [orderId] now and updates the list; null for an order not registered here. */
    @Throws(Exception::class)
    public suspend fun refresh(orderId: String): HiPayPendingPayment? = poller.refreshNow(orderId)

    /** Acknowledges [orderId] in the store and drops it from the list; whether an entry was removed. */
    @Throws(Exception::class)
    public suspend fun acknowledge(orderId: String): Boolean {
        val removed = withContext(storeDispatcher) { store.acknowledge(orderId) }
        poller.acknowledged(orderId)
        return removed
    }
}

/** A running observation or polling, stopped by [cancel]. */
@HiPayInternalApi
public class AuthorizationTracking internal constructor(private val job: Job) {
    public fun cancel() {
        job.cancel()
    }
}
