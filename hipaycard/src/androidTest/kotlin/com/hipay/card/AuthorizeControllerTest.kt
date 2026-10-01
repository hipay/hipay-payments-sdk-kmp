// A HiPayException can only be built inside the core: its constructor is internal there.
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
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `authorize()` and `tokenize()` on the native controller, mirroring the CMP controller's suite so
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
    fun tokenizeReturnsTheTokenWithNoOrder() {
        val controller = newCardController()
        try {
            val result = runBlocking { controller.tokenize() }

            assertEquals(token.token, result.token)
            assertTrue(orders.isEmpty())
            assertEquals("", controller.cvc)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun tokenize_withASelectedCard_returnsTheStoredTokenWithoutANetworkCall() {
        val (controller, card) = savedCardController()
        try {
            controller.tokenResolver = { fail("a saved card is never re-tokenized"); token }
            controller.orderResolver = { _, _ -> fail("tokenize places no order"); Transaction("error") }

            val result = runBlocking { controller.tokenize(multiUse = false) }

            assertEquals(card.token, result.token)
            assertEquals(1, result.multiUse)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun tokenizeRefusesAnUnpayableCardAndKeepsTheFields() {
        val controller = newCardController()
        try {
            controller.onExpiryChange("12")

            val e = runCatching { runBlocking { controller.tokenize() } }.exceptionOrNull()

            assertEquals(HiPayErrorCode.VALIDATION, e.hiPayCode())
            assertEquals("4111111111111111", controller.cardNumber)
            assertEquals("123", controller.cvc)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aFailedTokenizationKeepsTheFieldsButNotTheCvv() {
        val controller = newCardController()
        try {
            controller.tokenResolver = { throw IllegalStateException("vault unreachable") }

            assertTrue(runCatching { runBlocking { controller.tokenize() } }.isFailure)

            assertEquals("4111111111111111", controller.cardNumber)
            assertEquals("", controller.cvc)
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

    private fun Throwable?.hiPayCode(): HiPayErrorCode =
        (this as? HiPayException)?.code ?: throw AssertionError("expected a HiPayException, got $this")

    // ---- authorize(token) ----

    private fun HiPayCardEntryController.authorizeToken(
        t: CardToken = token,
        orderId: String = "AUTH-T",
        autoPresent3DS: Boolean = true,
    ) = runBlocking {
        authorize(t, orderId = orderId, amount = "1.00", description = "d", redirectScheme = "hipaydemo", autoPresent3DS = autoPresent3DS)
    }

    @Test
    fun authorizeFromATokenPlacesTheOrderWithoutTokenizingOrTouchingTheFields() {
        val controller = newCardController()
        try {
            controller.tokenResolver = { fail("a token authorization never tokenizes"); token }

            val result = controller.authorizeToken()

            val order = orders.single()
            assertEquals(Operation.AUTHORIZATION, order.operation)
            assertEquals(token.token, order.cardToken)
            assertEquals("visa", order.paymentProduct)
            assertFalse(order.oneClick)
            assertEquals(token.token, result.token)
            assertEquals("800000000001", result.transactionReference)
            assertEquals("116", result.transaction.status)
            assertEquals("4111111111111111", controller.cardNumber)
            assertEquals("123", controller.cvc)
            assertFalse(controller.isProcessing)
            val entry = controller.authorizations.value.single()
            assertEquals("AUTH-T", entry.orderId)
            assertTrue(entry.isOpen)
            assertTrue(entry.isAuthorization)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aMultiUseTokenIsDeclaredOneClickOnItsOwnNetwork() {
        val controller = newCardController()
        try {
            controller.authorizeToken(CardToken(token = "m".repeat(64), multiUse = 1, brand = "MASTERCARD"))

            assertTrue(orders.single().oneClick)
            assertEquals("mastercard", orders.single().paymentProduct)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aTokenWithAnUnknownBrandIsRefusedBeforeAnyOrder() {
        val controller = newCardController()
        try {
            val e = runCatching {
                controller.authorizeToken(CardToken(token = "u".repeat(64), brand = "future-brand"))
            }.exceptionOrNull()

            assertEquals(HiPayErrorCode.VALIDATION, e.hiPayCode())
            assertTrue(orders.isEmpty())
            assertTrue(controller.authorizations.value.isEmpty())
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aBlankTokenIsRefusedBeforeAnythingIsRecordedOrSent() {
        val controller = newCardController()
        try {
            val e = runCatching { controller.authorizeToken(CardToken(token = " ", brand = "VISA")) }.exceptionOrNull()

            assertEquals(HiPayErrorCode.VALIDATION, e.hiPayCode())
            assertTrue(orders.isEmpty())
            assertTrue(controller.authorizations.value.isEmpty())
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aTokenAuthorizeIsRefusedWhileAPaymentIsInFlight() {
        val controller = newCardController()
        try {
            var refused: Throwable? = null
            controller.orderResolver = { order, _ ->
                orders += order
                refused = runCatching { controller.authorizeToken(orderId = "AUTH-BUSY") }.exceptionOrNull()
                Transaction("completed")
            }

            runBlocking { controller.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo") }

            assertTrue(refused is IllegalStateException)
            assertEquals(1, orders.size)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aTokenAuthorizeThatFailsAfterTheOrderWasSentStillFollowsIt() {
        val controller = newCardController()
        try {
            controller.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }

            assertTrue(runCatching { controller.authorizeToken(orderId = "AUTH-T-FAIL") }.isFailure)

            val listed = controller.authorizations.value.single()
            assertEquals("AUTH-T-FAIL", listed.orderId)
            assertTrue(listed.isOpen)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aForwardingTokenAuthorizeGoesThroughThe3DSPath() {
        val controller = newCardController()
        try {
            controller.orderResolver = { _, _ ->
                Transaction("forwarding", transactionReference = "800000000009", forwardUrl = "https://stage-secure.example/3ds")
            }

            // Opted out of the in-SDK challenge: the forwarding transaction comes back for the host.
            val result = controller.authorizeToken(orderId = "AUTH-T-3DS", autoPresent3DS = false)

            assertEquals(TransactionState.FORWARDING, result.transaction.state)
            assertEquals("800000000009", result.transactionReference)
            assertTrue(controller.authorizations.value.single().isOpen)
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun authorizeFromAToken_ignoresTheSelectedSavedCard() {
        val (controller, card) = savedCardController()
        try {
            controller.orderResolver = { order, _ ->
                orders += order
                Transaction("completed", status = "116", transactionReference = "800000000002")
            }
            val other = CardToken(token = "b".repeat(64), multiUse = 0, brand = "mastercard")

            val result = controller.authorizeToken(other, orderId = "AUTH-T-OC")

            assertEquals(other.token, orders.single().cardToken)
            assertFalse(orders.single().oneClick)
            assertEquals(other.token, result.token)
            assertEquals(card, controller.selectedSavedCard)
        } finally {
            controller.dispose()
        }
    }

    private fun unknownToken() = HiPayException(code = HiPayErrorCode.SERVER, message = "Unknown Token", httpStatus = 500, apiCode = 3040001)

    @Test
    fun authorizeFromAToken_aRejectedStoredToken_purgesThatCard_andThrowsCardNoLongerValid() {
        val (controller, card) = savedCardController()
        try {
            controller.orderResolver = { _, _ -> throw unknownToken() }

            val e = runCatching {
                controller.authorizeToken(CardToken(token = card.token, multiUse = 1, brand = "VISA"), orderId = "AUTH-T-CNLV")
            }.exceptionOrNull()

            assertEquals(HiPayErrorCode.CARD_NO_LONGER_VALID, e.hiPayCode())
            assertTrue(controller.savedCards.isEmpty())
            assertEquals(null, controller.selectedSavedCard)
            assertTrue(runBlocking(Dispatchers.IO) { createSecureCardStore(context, config).list() }.isEmpty())
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun authorizeFromAToken_aRejectedForeignToken_isRethrown_andKeepsTheSavedCards() {
        val (controller, card) = savedCardController()
        try {
            controller.orderResolver = { _, _ -> throw unknownToken() }

            val e = runCatching {
                controller.authorizeToken(CardToken(token = "b".repeat(64), brand = "VISA"), orderId = "AUTH-T-FOREIGN")
            }.exceptionOrNull()

            assertEquals(HiPayErrorCode.SERVER, e.hiPayCode())
            assertEquals(card, controller.selectedSavedCard)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun authorizeFromAToken_aDecline_leavesTheSelectedCardAndItsErrorAlone() {
        val (controller, card) = savedCardController()
        try {
            controller.orderResolver = { _, _ -> Transaction("declined", status = "113", transactionReference = "800000000003") }

            controller.authorizeToken(CardToken(token = "b".repeat(64), brand = "VISA"), orderId = "AUTH-T-DECL")

            assertEquals(card, controller.selectedSavedCard)
            assertEquals(null, controller.lastOneClickError)
        } finally {
            controller.dispose()
        }
    }

    // ---- the payer's co-badge choice at tokenize() ----

    // A CB/Visa card offered as CB (default) then Visa; the vault reports it as CB.
    private val cbToken = CardToken(token = "c".repeat(64), multiUse = 0, brand = "CB")

    private fun coBadgedController() =
        HiPayCardEntryController(config, scope = CoroutineScope(Dispatchers.Unconfined)).withOfflineCeiling().apply {
            bindPresentationContext(context)
            cardInfoResolver = { CardInfo(brand = "VISA", domesticNetwork = "cb") }
            tokenResolver = { cbToken }
            orderResolver = { order, _ ->
                orders += order
                Transaction("completed", status = "116", transactionReference = "800000000001")
            }
            onHolderChange("JANE DOE")
            onNumberChange("4484120000000029")
            onExpiryChange("1231")
            onCvcChange("123")
            assertEquals(HiPayCardNetwork.CB, selectedNetwork)
            selectNetwork(HiPayCardNetwork.VISA)
        }

    @Test
    fun theNetworkChosenAtTokenizeIsTheProductOfThatTokensOrder() {
        val controller = coBadgedController()
        try {
            val t = runBlocking { controller.tokenize() }
            controller.authorizeToken(t)

            assertEquals("visa", orders.single().paymentProduct)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun aForeignTokenOfTheSameBrandKeepsTheBrandMapping() {
        val controller = coBadgedController()
        try {
            runBlocking { controller.tokenize() }
            controller.authorizeToken(CardToken(token = "f".repeat(64), brand = "CB"))

            assertEquals("cb", orders.single().paymentProduct)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun theChoiceIsSpentByOneOrder() {
        val controller = coBadgedController()
        try {
            val t = runBlocking { controller.tokenize() }
            controller.authorizeToken(t, orderId = "AUTH-T1")
            controller.authorizeToken(t, orderId = "AUTH-T2")

            assertEquals(listOf("visa", "cb"), orders.map { it.paymentProduct })
        } finally {
            controller.dispose()
        }
    }
}
