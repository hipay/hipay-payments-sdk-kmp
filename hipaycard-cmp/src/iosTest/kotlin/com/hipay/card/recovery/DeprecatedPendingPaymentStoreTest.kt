@file:OptIn(com.hipay.core.monitoring.HiPayInternalApi::class)
@file:Suppress("DEPRECATION")

package com.hipay.card.recovery

import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

// An app still calling the 1.2.0 entry point reads and writes the very same store as the SDK.
class DeprecatedPendingPaymentStoreTest {

    private val config = HiPayConfig("deprecated-store-test-user", "pw", Environment.STAGE)

    @AfterTest
    fun tearDown() {
        val store = openPendingPaymentStore(config)
        store.unresolvedPayments().forEach { store.acknowledge(it.orderId) }
    }

    @Test
    fun theDeprecatedEntryPointSharesTheSdkStore() {
        createPendingPaymentStore(config).record("OLD-1", "10.00", "EUR")
        openPendingPaymentStore(config).record("NEW-1", "5.00", "EUR")

        val seenByOld = createPendingPaymentStore(config).unresolvedPayments().map { it.orderId }.toSet()
        val seenByNew = openPendingPaymentStore(config).unresolvedPayments().map { it.orderId }.toSet()

        assertEquals(setOf("OLD-1", "NEW-1"), seenByOld)
        assertEquals(seenByOld, seenByNew)
    }
}
