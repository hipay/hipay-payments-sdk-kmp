package com.hipay.card.authorization

import com.hipay.card.recovery.FakeRawSecureStore
import com.hipay.card.recovery.PendingPaymentStore
import com.hipay.card.store.StrictRawSecureStore
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.monitoring.HiPayInternalApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Swift card controller relies on: the list, the recorded snapshot and acknowledge. */
@OptIn(HiPayInternalApi::class)
class IosAuthorizationTrackerTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val store = PendingPaymentStore(FakeRawSecureStore(), { 1_000L })
    private val tracker = IosAuthorizationTracker(config, store)

    @Test
    fun aRecordedAuthorizationIsListedFromItsEntry_andAcknowledged() = runTest {
        store.record("AUTH-1", "1.00", "EUR", authorization = true)

        tracker.register("AUTH-1", "sig", "1.00", "EUR")

        val listed = tracker.authorizations().single()
        assertTrue(listed.isAuthorization)
        assertTrue(listed.isOpen)
        assertTrue(tracker.acknowledge("AUTH-1"))
        assertTrue(tracker.authorizations().isEmpty())
        assertTrue(store.unresolvedPayments().isEmpty())
        assertFalse(tracker.acknowledge("AUTH-1"))
    }

    // An order the store never recorded is still listed, but its read throws rather than drop it.
    @Test
    fun anUnrecordedAuthorizationIsListedAndItsReadThrows() = runTest {
        tracker.register("AUTH-2", null, "1.00", "EUR")

        assertEquals("AUTH-2", tracker.authorizations().single().orderId)
        assertEquals(HiPayErrorCode.VALIDATION, assertFailsWith<HiPayException> { tracker.refresh("AUTH-2") }.code)
        assertEquals("AUTH-2", tracker.authorizations().single().orderId)
        assertNull(tracker.refresh("UNKNOWN"))
    }

    // A store that cannot answer says nothing about the record: the order's reads go on, they are not
    // refused as unrecorded.
    @Test
    fun anUnreadableStoreLeavesTheRecordUnknown() = runTest {
        val unreadable = object : StrictRawSecureStore {
            override fun read(): String? = null
            override fun readOrThrow(): String? = error("keychain read failed (status -25308)")
            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        val tracker = IosAuthorizationTracker(config, PendingPaymentStore(unreadable, { 1_000L }))

        tracker.register("AUTH-3", null, "1.00", "EUR")

        assertEquals("AUTH-3", tracker.authorizations().single().orderId)
        val failure = assertFailsWith<IllegalStateException> { tracker.refresh("AUTH-3") }
        assertTrue("keychain" in failure.message.orEmpty(), "the store's own failure, not 'never recorded'")
    }
}
