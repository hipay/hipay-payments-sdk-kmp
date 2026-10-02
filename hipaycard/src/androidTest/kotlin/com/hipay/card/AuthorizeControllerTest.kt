// A HiPayPendingPayment can only be built inside the core: its constructor is internal there.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.hipay.card

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hipay.card.model.CardInfo
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.hiPayPaymentRecovery
import com.hipay.card.store.SavedCard
import com.hipay.card.store.createSecureCardStore
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `authorize()` on the native controller, mirroring the CMP controller's suite so
 * the two cannot drift. No network: the vault and the order go through the controller's test seams.
 */
@OptIn(HiPayExperimentalApi::class, HiPayInternalApi::class)
@RunWith(AndroidJUnit4::class)
class AuthorizeControllerTest {

    private val config = HiPayConfig("authorize-controller-test-user", "pw", Environment.STAGE)
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val token = CardToken(token = "a".repeat(64), multiUse = 0, brand = "VISA", pan = "411111xxxxxx1111")
    private val orders = mutableListOf<OrderRequest>()

    private fun clearAll() {
        val recovery = hiPayPaymentRecovery(context, config)
        runBlocking { recovery.unresolvedPayments().forEach { recovery.acknowledge(it.orderId) } }
        runBlocking(Dispatchers.IO) { createSecureCardStore(context, config).clearAll() }
    }

    @Before
    fun clean() = clearAll()

    @After
    fun cleanUp() = clearAll()

    private fun newCardController() = HiPayCardEntryController(config).withOfflineCeiling().apply {
        bindPresentationContext(context)
        cardInfoResolver = { CardInfo() }
        tokenResolver = { token }
        orderResolver = { order, _ ->
            orders += order
            Transaction("completed", status = "116", transactionReference = "800000000001")
        }
        onHolderChange("JANE DOE")
        onNumberChange("4111111111111111")
        onExpiryChange("1231")
        onCvcChange("123")
    }

    private fun savedCardController(): Pair<HiPayCardEntryController, SavedCard> {
        val card = SavedCard(
            token = "t".repeat(64), maskedPan = "411111xxxxxx1111", network = "VISA",
            holder = "JANE DOE", expiryMonth = "12", expiryYear = "2031",
        )
        runBlocking(Dispatchers.IO) { assertTrue(createSecureCardStore(context, config).save(card, consentGiven = true)) }
        val controller = HiPayCardEntryController(config, oneClickEnabled = true).withOfflineCeiling()
        controller.bindPresentationContext(context)
        runBlocking { controller.refreshSavedCards() }
        return controller to controller.savedCards.first()
    }

    @Test
    fun authorizePlacesAnAuthorizationAndReturnsTheTokenAndReference() {
        val controller = newCardController()
        try {
            val result = runBlocking {
                controller.authorize(orderId = "AUTH-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            }

            val order = orders.single()
            assertEquals(Operation.AUTHORIZATION, order.operation)
            assertEquals(token.token, order.cardToken)
            assertEquals(token.token, result.token)
            assertEquals("800000000001", result.transactionReference)
            assertEquals("116", result.transaction.status)
            assertEquals("", controller.cvc)
            // Recorded as an authorization: the store keeps it open at 116.
            assertEquals("116", controller.authorizations.value.single().status)
            assertTrue(controller.authorizations.value.single().isOpen)
            assertTrue(controller.authorizations.value.single().isAuthorization)
            assertFalse(controller.authorizations.value.single().toString().contains(token.token))
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun authorize_withASelectedCard_authorizesTheStoredToken() {
        val (controller, card) = savedCardController()
        try {
            controller.orderResolver = { order, _ ->
                orders += order
                Transaction("completed", status = "116", transactionReference = "800000000001")
            }

            val result = runBlocking {
                controller.authorize(orderId = "AUTH-2", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            }

            val order = orders.single()
            assertEquals(Operation.AUTHORIZATION, order.operation)
            assertTrue(order.oneClick)
            assertEquals(card.token, result.token)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun anAuthorizeThatFailsAfterTheOrderWasSentStillFollowsIt() {
        val controller = newCardController()
        try {
            controller.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }

            assertTrue(
                runCatching {
                    runBlocking {
                        controller.authorize(orderId = "AUTH-3", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                    }
                }.isFailure,
            )

            val listed = controller.authorizations.value.single()
            assertEquals("AUTH-3", listed.orderId)
            assertTrue(listed.isOpen)
        } finally {
            controller.dispose()
        }
    }

    // ---- acknowledge() / refresh() keep the list in step ----

    private fun captured(orderId: String) = com.hipay.card.recovery.HiPayPendingPayment(
        orderId, TransactionState.COMPLETED, "1.00", "EUR", 0, true,
        status = "118", isOpen = false, isAuthorization = true,
    )

    @Test
    fun acknowledgeDropsTheOrderAtOnceEvenOnceResolved_andClearsTheStore() {
        val controller = newCardController()
        try {
            controller.refreshResolver = { orderId, _ -> captured(orderId) }
            runBlocking {
                controller.authorize(orderId = "AUTH-ACK", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                controller.refresh("AUTH-ACK")
            }
            assertFalse(controller.authorizations.value.single().isOpen)

            assertTrue(runBlocking { controller.acknowledge("AUTH-ACK") })

            assertTrue(controller.authorizations.value.isEmpty())
            val left = runBlocking { hiPayPaymentRecovery(context, config).unresolvedPayments() }
            assertTrue(left.none { it.orderId == "AUTH-ACK" })
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun refreshReadsWithTheAuthorizeSignatureAndUpdatesTheListAtOnce() {
        val controller = newCardController()
        try {
            val signatures = mutableListOf<String?>()
            controller.refreshResolver = { orderId, signature -> signatures += signature; captured(orderId) }

            val refreshed = runBlocking {
                controller.authorize(
                    orderId = "AUTH-REF", amount = "1.00", description = "d", redirectScheme = "hipaydemo", signature = "order-sig",
                )
                controller.refresh("AUTH-REF")
            }

            assertEquals("118", refreshed?.status)
            assertEquals(listOf<String?>("order-sig"), signatures)
            val listed = controller.authorizations.value.single()
            assertEquals("118", listed.status)
            assertFalse(listed.isOpen)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun refreshOfAnOrderThisControllerDidNotAuthorizeIsNull() {
        val controller = newCardController()
        try {
            var reads = 0
            controller.refreshResolver = { orderId, _ -> reads++; captured(orderId) }

            assertEquals(null, runBlocking { controller.refresh("UNKNOWN") })
            assertEquals(0, reads)
        } finally {
            controller.dispose()
        }
    }
}
