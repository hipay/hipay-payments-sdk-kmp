package com.hipay.card.authorization

import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(HiPayInternalApi::class, HiPayExperimentalApi::class, ExperimentalCoroutinesApi::class)
class AuthorizationPollerTest {

    private fun entry(
        orderId: String = "ORDER-1",
        status: String? = "116",
        open: Boolean = true,
        createdAt: Long = 0,
    ) = HiPayPendingPayment(
        orderId = orderId,
        lastState = TransactionState.COMPLETED,
        amount = "1.00",
        currency = "EUR",
        createdAt = createdAt,
        referenceKnown = true,
        status = status,
        isOpen = open,
        isAuthorization = true,
    )

    private fun httpFailure(status: Int, code: HiPayErrorCode) =
        HiPayException(code = code, message = "HTTP $status", httpStatus = status)

    /** A poller on the test's virtual clock, recording when each read happened and for which order. */
    private class Harness(scope: TestScope, answer: (orderId: String, n: Int) -> HiPayPendingPayment?) {
        val reads = mutableListOf<Pair<String, Long>>()
        val signatures = mutableListOf<String?>()
        val poller = AuthorizationPoller(
            refresh = { orderId, signature ->
                reads += orderId to scope.testScheduler.currentTime
                signatures += signature
                answer(orderId, reads.count { it.first == orderId })
            },
            now = { scope.testScheduler.currentTime },
        )

        fun times(orderId: String = "ORDER-1") = reads.filter { it.first == orderId }.map { it.second }

        fun register(snapshot: HiPayPendingPayment?, orderId: String = snapshot?.orderId ?: "ORDER-1") =
            poller.register(orderId, "sig", "1.00", "EUR", snapshot)
    }

    @Test
    fun theBackoffIsFiveTenTwentyThenThirtySeconds() = runTest {
        val h = Harness(this) { _, _ -> entry() }
        h.register(entry())
        val job = launch { h.poller.run() }

        advanceTimeBy(125_001)

        assertEquals(listOf(5_000L, 15_000L, 35_000L, 65_000L, 95_000L, 125_000L), h.times())
        assertEquals("sig", h.signatures.distinct().single(), "the signature of the authorize() call")
        job.cancel()
    }

    @Test
    fun eachOrderKeepsItsOwnSchedule() = runTest {
        val h = Harness(this) { orderId, _ -> entry(orderId, createdAt = 0) }
        h.register(entry("A"))
        val job = launch { h.poller.run() }
        advanceTimeBy(12_000)
        h.register(entry("B"))

        advanceTimeBy(40_000)

        assertEquals(listOf(5_000L, 15_000L, 35_000L), h.times("A"))
        assertEquals(listOf(17_000L, 27_000L, 47_000L), h.times("B"), "B's first read 5 s after its own registration")
        job.cancel()
    }

    @Test
    fun aTerminalStatusStopsPollingAndUpdatesTheList() = runTest {
        val h = Harness(this) { _, n -> if (n < 2) entry() else entry(status = "118", open = false) }
        h.register(entry())
        val job = launch { h.poller.run() }

        advanceTimeBy(600_000)

        assertEquals(2, h.reads.size)
        assertEquals("118", h.poller.authorizations.value.single().status)
        job.cancel()
    }

    @Test
    fun theCapCountsFromTheRecordTimeNotTheRegistration() = runTest {
        val h = Harness(this) { _, _ -> entry(createdAt = 0) }
        advanceTimeBy(590_000)
        // Recorded at 0, registered almost ten minutes later: one read at most, then the cap.
        h.register(entry(createdAt = 0))
        val job = launch { h.poller.run() }

        advanceTimeBy(3_600_000)

        assertEquals(listOf(595_000L), h.times())
        assertEquals("116", h.poller.authorizations.value.single().status, "the entry stays listed")
        job.cancel()
    }

    @Test
    fun pollingStopsAtTheCap() = runTest {
        val h = Harness(this) { _, _ -> entry() }
        h.register(entry(createdAt = 0))
        val job = launch { h.poller.run() }

        advanceTimeBy(3_600_000)

        assertTrue(h.times().last() < AUTHORIZATION_POLL_CAP_MILLIS, "${h.times()}")
        assertEquals(21, h.reads.size)
        job.cancel()
    }

    @Test
    fun aRefused401StopsPollingWhetherItCameAsApiOrClient() = runTest {
        listOf(HiPayErrorCode.API, HiPayErrorCode.CLIENT).forEach { code ->
            val h = Harness(this) { _, _ -> throw httpFailure(401, code) }
            h.register(entry(createdAt = testScheduler.currentTime))
            val job = launch { h.poller.run() }

            advanceTimeBy(600_000)

            assertEquals(1, h.reads.size, "$code")
            assertEquals(1, h.poller.authorizations.value.size, "the entry is left for acknowledge() or the TTL")
            job.cancel()
        }
    }

    @Test
    fun anyOtherFailureIsRetriedOnTheNextBeat() = runTest {
        val h = Harness(this) { _, n ->
            when (n) {
                1 -> throw httpFailure(404, HiPayErrorCode.API)
                2 -> throw HiPayException(code = HiPayErrorCode.NETWORK, message = "down")
                3 -> throw IllegalStateException("store unavailable")
                else -> entry(status = "118", open = false)
            }
        }
        h.register(entry())
        val job = launch { h.poller.run() }

        advanceTimeBy(600_000)

        assertEquals(listOf(5_000L, 15_000L, 35_000L, 65_000L), h.times(), "retried on the backoff")
        assertEquals("118", h.poller.authorizations.value.single().status)
        job.cancel()
    }

    @Test
    fun onlyAPositivelyAbsentEntryIsDropped() = runTest {
        val h = Harness(this) { _, _ -> null }
        h.register(entry())
        val job = launch { h.poller.run() }

        advanceTimeBy(600_000)

        assertEquals(1, h.reads.size)
        assertTrue(h.poller.authorizations.value.isEmpty())
        job.cancel()
    }

    @Test
    fun anOrderTheStoreNeverRecordedIsStillListedAndPolled() = runTest {
        val h = Harness(this) { _, _ -> throw IllegalStateException("no recovery entry") }
        h.register(snapshot = null, orderId = "LOST-1")

        val listed = h.poller.authorizations.value.single()
        assertEquals("LOST-1", listed.orderId)
        assertTrue(listed.isOpen)
        assertTrue(listed.isAuthorization)
        val job = launch { h.poller.run() }
        advanceTimeBy(40_000)
        assertEquals(3, h.times("LOST-1").size, "retried, never dropped")
        job.cancel()
    }

    @Test
    fun aSecondRunWaitsAndTakesOverWhenTheFirstIsCancelled() = runTest {
        val h = Harness(this) { _, _ -> entry() }
        h.register(entry())
        val hosts = launch { h.poller.run() }
        runCurrent()
        val cardView = launch { h.poller.run() }
        advanceTimeBy(5_001)
        assertEquals(1, h.reads.size, "one read per beat, not two")
        assertFalse(cardView.isCompleted, "the second caller waits rather than returning")

        hosts.cancel()
        advanceTimeBy(5_001)

        assertEquals(2, h.reads.size, "the card view keeps polling")
        cardView.cancel()
    }

    @Test
    fun theBackoffRestartsOnEachRun() = runTest {
        val h = Harness(this) { _, _ -> entry() }
        h.register(entry())
        val first = launch { h.poller.run() }
        advanceTimeBy(35_001) // three beats: 5, 15, 35
        first.cancel()
        runCurrent()

        val second = launch { h.poller.run() }
        advanceTimeBy(5_001)

        assertEquals(listOf(5_000L, 15_000L, 35_000L, 40_001L), h.times())
        second.cancel()
    }

    @Test
    fun aResultNeverOverwritesAnOrderRegisteredAgainMeanwhile() = runTest {
        lateinit var h: Harness
        h = Harness(this) { _, _ ->
            // The same order id registered again while its read is in flight.
            h.register(entry(status = "112"))
            entry(status = "118", open = false)
        }
        h.register(entry())
        val job = launch { h.poller.run() }

        advanceTimeBy(5_001)

        val listed = h.poller.authorizations.value.single()
        assertEquals("112", listed.status)
        assertTrue(listed.isOpen)
        job.cancel()
    }

    @Test
    fun anOrderRegisteredWhileIdleIsPickedUp() = runTest {
        val h = Harness(this) { _, _ -> entry(status = "118", open = false) }
        val job = launch { h.poller.run() }
        advanceTimeBy(60_000)
        assertTrue(h.reads.isEmpty(), "nothing to follow yet")

        h.register(entry(createdAt = 60_000))
        advanceTimeBy(5_001)

        assertEquals(listOf(65_000L), h.times())
        job.cancel()
    }

    @Test
    fun anAlreadyResolvedOrderIsListedButNeverPolled() = runTest {
        val h = Harness(this) { _, _ -> entry() }
        h.register(entry(status = "113", open = false))
        val job = launch { h.poller.run() }

        advanceTimeBy(600_000)

        assertTrue(h.reads.isEmpty())
        assertEquals("113", h.poller.authorizations.value.single().status)
        job.cancel()
    }

    @Test
    fun theAuthorizationNeverShowsItsToken() {
        val auth = HiPayAuthorization(
            token = "a".repeat(64),
            transactionReference = "800000000001",
            transaction = Transaction.verificationPending("800000000001"),
        )

        assertTrue(!auth.toString().contains("a".repeat(64)), auth.toString())
    }
}
