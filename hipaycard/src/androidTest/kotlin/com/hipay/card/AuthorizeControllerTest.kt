// A HiPayPendingPayment and a HiPayException can only be built inside the core: their constructors are internal.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.hipay.card

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hipay.card.model.CardInfo
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.createPendingPaymentStore
import com.hipay.card.recovery.hiPayPaymentRecovery
import com.hipay.card.store.SavedCard
import com.hipay.card.store.createSecureCardStore
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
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
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `authorize()` on the native controller, mirroring the CMP controller's suite so
 * the two cannot drift. No network: the vault and the order go through the controller's test seams.
 */
@OptIn(HiPayInternalApi::class)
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

    // An order sent without a record is still followed on failure; the store cannot answer for it.
    @Test
    fun aFailedRecordIsStillFollowedOnFailure() {
        val controller = newCardController()
        try {
            controller.recoveryStoreFactory = { error("datastore unavailable") }
            controller.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }

            assertTrue(
                runCatching {
                    runBlocking {
                        controller.authorize(orderId = "AUTH-NOREC", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                    }
                }.isFailure,
            )

            assertEquals("AUTH-NOREC", controller.authorizations.value.single().orderId)
            val read = runCatching { runBlocking { controller.refreshAuthorization("AUTH-NOREC") } }
            assertEquals(HiPayErrorCode.VALIDATION, (read.exceptionOrNull() as? HiPayException)?.code)
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    // A saved card the gateway rejects in a 5xx: thrown as no longer valid, purged, not followed.
    @Test
    fun authorize_withASelectedCard_rejectedInAServerError_purgesTheCard() {
        val (controller, _) = savedCardController()
        try {
            controller.orderResolver = { _, _ ->
                throw HiPayException(HiPayErrorCode.SERVER, "Unknown Token", httpStatus = 500, apiCode = 3040001)
            }

            val thrown = runCatching {
                runBlocking {
                    controller.authorize(orderId = "AUTH-OC-GONE", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                }
            }.exceptionOrNull()

            assertEquals(HiPayErrorCode.CARD_NO_LONGER_VALID, (thrown as HiPayException).code)
            assertTrue(controller.savedCards.isEmpty())
            assertTrue(controller.authorizations.value.isEmpty())
        } finally {
            controller.dispose()
        }
    }

    // saveCard: a reusable token, and the card is saved only once the authorization is accepted.
    @Test
    fun authorize_saveCard_savesOnlyAnAcceptedAuthorization_andReturnsTheSavedToken() {
        val reusable = CardToken(
            token = "r".repeat(64), multiUse = 1, brand = "VISA", pan = "411111xxxxxx1111",
            cardExpiryMonth = "12", cardExpiryYear = "2031", cardHolder = "JANE DOE",
        )
        fun authorizeSaving(orderId: String, answer: Transaction): Pair<HiPayCardEntryController, String> {
            val controller = newCardController()
            controller.tokenResolver = { reusable }
            controller.orderResolver = { _, _ -> answer }
            val result = runBlocking {
                controller.authorize(orderId = orderId, amount = "1.00", description = "d", redirectScheme = "hipaydemo", saveCard = true)
            }
            return controller to result.token
        }
        val (declined, _) = authorizeSaving("SAVE-1", Transaction("declined", status = "113"))
        declined.dispose()
        assertTrue(runBlocking(Dispatchers.IO) { createSecureCardStore(context, config).list() }.isEmpty())

        val (accepted, token) = authorizeSaving("SAVE-2", Transaction("completed", status = "116", transactionReference = "800000000001"))
        try {
            assertEquals(com.hipay.card.store.SavedCardOutcome.SAVED, accepted.lastSaveOutcome)
            val saved = runBlocking(Dispatchers.IO) { createSecureCardStore(context, config).list() }.single()
            assertEquals(saved.token, token)
        } finally {
            accepted.dispose()
        }
    }

    // A selected saved card: no tokenization, and saveCard ignored.
    @Test
    fun authorize_withASelectedCard_ignoresSaveCard() {
        val (controller, card) = savedCardController()
        try {
            var tokenized = false
            controller.tokenResolver = { tokenized = true; token }
            controller.orderResolver = { _, _ -> Transaction("completed", status = "116", transactionReference = "800000000001") }

            val result = runBlocking {
                controller.authorize(orderId = "AUTH-OC-SAVE", amount = "1.00", description = "d", redirectScheme = "hipaydemo", saveCard = true)
            }

            assertFalse(tokenized)
            assertEquals(card.token, result.token)
            assertEquals(1, runBlocking(Dispatchers.IO) { createSecureCardStore(context, config).list() }.size)
            assertNull(controller.lastSaveOutcome)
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
                controller.refreshAuthorization("AUTH-ACK")
            }
            assertFalse(controller.authorizations.value.single().isOpen)

            assertTrue(runBlocking { controller.acknowledgeAuthorization("AUTH-ACK") })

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
                controller.refreshAuthorization("AUTH-REF")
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

            assertEquals(null, runBlocking { controller.refreshAuthorization("UNKNOWN") })
            assertEquals(0, reads)
        } finally {
            controller.dispose()
        }
    }

    // The same order as pay(), field for field, but the operation.
    @Test
    fun authorizeSendsWhatPaySendsButTheOperation() {
        val controller = newCardController()
        try {
            runBlocking {
                controller.pay(orderId = "AUTH-F", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                controller.onHolderChange("JANE DOE")
                controller.onNumberChange("4111111111111111")
                controller.onExpiryChange("1231")
                controller.onCvcChange("123")
                controller.authorize(orderId = "AUTH-F", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            }
            val (sale, authorization) = orders
            assertEquals(Operation.SALE, sale.operation)
            assertEquals(Operation.AUTHORIZATION, authorization.operation)
            listOf<(OrderRequest) -> Any?>(
                { it.orderId }, { it.amount }, { it.currency }, { it.cardToken }, { it.eci },
                { it.authenticationIndicator }, { it.paymentProduct }, { it.oneClick },
            ).forEach { field -> assertEquals(field(sale), field(authorization)) }
        } finally {
            controller.dispose()
        }
    }

    // A lost or 5xx order response: no exception, pending, no reference, and the order is followed.
    @Test
    fun aLostOrFailedOrderResponseIsPendingAndFollowed() {
        listOf(HiPayErrorCode.NETWORK to null, HiPayErrorCode.SERVER to 503).forEach { (code, status) ->
            val controller = newCardController()
            try {
                controller.orderResolver = { _, _ -> throw HiPayException(code, "no answer", httpStatus = status) }
                val result = runBlocking {
                    controller.authorize(orderId = "AUTH-LOST", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                }
                assertEquals(TransactionState.PENDING, result.transaction.state)
                assertNull(result.transactionReference)
                assertTrue(controller.authorizations.value.single().isOpen)
            } finally {
                controller.dispose()
            }
        }
    }

    @Test
    fun saveCardTokenizesMultiUseAndANewCardSingleUse() {
        val vaulted = mutableListOf<Boolean>()
        listOf(false, true).forEach { save ->
            val controller = newCardController()
            try {
                controller.tokenResolver = { multiUse -> vaulted += multiUse; token }
                runBlocking {
                    controller.authorize(
                        orderId = "AUTH-S$save", amount = "1.00", description = "d", redirectScheme = "hipaydemo", saveCard = save,
                    )
                }
            } finally {
                controller.dispose()
            }
        }
        assertEquals(listOf(false, true), vaulted)
    }

    // A second authorize() while a payment is in flight is refused, and places no order.
    @Test
    fun anAuthorizeIsRefusedWhileAPaymentIsInFlight() {
        val controller = newCardController()
        try {
            controller.orderResolver = { order, _ ->
                orders += order
                try {
                    controller.authorize(orderId = "AUTH-2ND", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                    fail("a second call must be refused")
                } catch (e: HiPayException) {
                    assertEquals(HiPayErrorCode.VALIDATION, e.code)
                }
                Transaction("completed")
            }
            runBlocking { controller.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo") }
            assertEquals(1, orders.size)
        } finally {
            controller.dispose()
        }
    }


    private fun HiPayCardEntryController.reEnterCard() {
        onHolderChange("JANE DOE")
        onNumberChange("4111111111111111")
        onExpiryChange("1231")
        onCvcChange("123")
    }

    // A challenge resolves for authorize() exactly as for pay(), on the same simulated answers.
    @Test
    fun threeDSOutcomesMatchPay() {
        val forwarding = Transaction("forwarding", status = "140", transactionReference = "800000000001", forwardUrl = "https://3ds.example")
        val accept = "hipaydemo://hipay-payments/gateway/orders/AUTH-3DS/accept"
        val cases = listOf(
            Triple(accept, Transaction("completed", status = "116", transactionReference = "800000000001"), TransactionState.COMPLETED),
            Triple(null, Transaction("forwarding", transactionReference = "800000000001"), TransactionState.FORWARDING),
            Triple(accept, Transaction("declined", status = "113", transactionReference = "800000000001"), TransactionState.DECLINED),
            Triple(accept, null, TransactionState.PENDING),
        )
        cases.forEach { (callback, read, expected) ->
            fun challenged() = newCardController().apply {
                orderResolver = { order, _ -> orders += order; forwarding }
                challengeResolver = { callback }
                transactionResolver = { _, _ -> read ?: throw IllegalStateException("unreadable") }
            }
            val sale = challenged()
            val authorizing = challenged()
            try {
                val paid = runBlocking { sale.pay(orderId = "SALE-3DS", amount = "1.00", description = "d", redirectScheme = "hipaydemo") }
                val authorized = runBlocking {
                    authorizing.authorize(orderId = "AUTH-3DS", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                }
                assertEquals(expected, paid.state)
                assertEquals(paid.state, authorized.transaction.state)
                assertEquals(paid.status, authorized.transaction.status)
            } finally {
                sale.dispose()
                authorizing.dispose()
            }
        }
    }

    // A refusal proves no order exists: thrown, not followed, and its store entry removed.
    @Test
    fun aRefusedAuthorizationIsNeitherFollowedNorKept() {
        listOf(
            HiPayException(HiPayErrorCode.API, "refused", httpStatus = 400, apiCode = 1000),
            HiPayException(HiPayErrorCode.CARD_NO_LONGER_VALID, "gone"),
            HiPayException(HiPayErrorCode.SERVER, "Unknown Token", httpStatus = 500, apiCode = 3040001),
        ).forEach { refusal ->
            val controller = newCardController()
            try {
                controller.orderResolver = { _, _ -> throw refusal }
                val thrown = runCatching {
                    runBlocking {
                        controller.authorize(orderId = "AUTH-REFUSED", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                    }
                }.exceptionOrNull()
                assertTrue(thrown is HiPayException)
                assertTrue(controller.authorizations.value.isEmpty())
                assertFalse(controller.isProcessing)
                val left = runBlocking { hiPayPaymentRecovery(context, config).unresolvedPayments() }
                assertTrue(left.none { it.orderId == "AUTH-REFUSED" })
            } finally {
                controller.dispose()
            }
        }
    }

    // A retry with the same order id after a lost answer: the gateway refuses it as already paid, and
    // the first authorization stays recorded and followed.
    @Test
    fun aReusedOrderIdKeepsFollowingTheFirstAuthorization() {
        val controller = newCardController()
        try {
            controller.orderResolver = { _, _ -> throw HiPayException(HiPayErrorCode.NETWORK, "no answer") }
            runBlocking {
                controller.authorize(orderId = "AUTH-REUSED", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            }
            runBlocking(Dispatchers.IO) {
                createPendingPaymentStore(context, config)
                    .complete("AUTH-REUSED", "800000000001", TransactionState.COMPLETED, "116")
            }
            controller.onCvcChange("123")
            controller.orderResolver = { _, _ ->
                throw HiPayException(HiPayErrorCode.API, "already paid", httpStatus = 400, apiCode = 3010004)
            }

            val thrown = runCatching {
                runBlocking {
                    controller.authorize(orderId = "AUTH-REUSED", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                }
            }.exceptionOrNull()

            assertEquals(3010004, (thrown as HiPayException).apiCode)
            assertEquals("AUTH-REUSED", controller.authorizations.value.single().orderId)
            val kept = runBlocking { hiPayPaymentRecovery(context, config).unresolvedPayments() }
                .single { it.orderId == "AUTH-REUSED" }
            assertEquals("116", kept.status)
            assertTrue(kept.referenceKnown)
            assertFalse(controller.isProcessing)
        } finally {
            controller.dispose()
        }
    }

    // pay() keeps its own rule: a 5xx is an answer, thrown as before.
    @Test
    fun aServerErrorOnASaleStillThrows() {
        val controller = newCardController()
        try {
            controller.orderResolver = { _, _ -> throw HiPayException(HiPayErrorCode.SERVER, "boom", httpStatus = 503) }
            val thrown = runCatching {
                runBlocking { controller.pay(orderId = "SALE-5XX", amount = "1.00", description = "d", redirectScheme = "hipaydemo") }
            }.exceptionOrNull()
            assertEquals(HiPayErrorCode.SERVER, (thrown as HiPayException).code)
        } finally {
            controller.dispose()
        }
    }

    @Test
    fun theListIsNewestFirst() {
        val controller = newCardController()
        try {
            runBlocking {
                controller.authorize(orderId = "AUTH-OLD", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
                controller.reEnterCard()
                controller.authorize(orderId = "AUTH-NEW", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            }
            assertEquals(listOf("AUTH-NEW", "AUTH-OLD"), controller.authorizations.value.map { it.orderId })
        } finally {
            controller.dispose()
        }
    }

    // The CVV is used by the tokenization and kept until it succeeds; a failed one leaves authorize()
    // exactly where it leaves pay(): every entered field cleared on the way out, the controller free.
    @Test
    fun aFailedTokenizationLeavesTheSameStateAsPay() {
        listOf<suspend HiPayCardEntryController.() -> Unit>(
            { pay(orderId = "SALE-TOK", amount = "1.00", description = "d", redirectScheme = "hipaydemo") },
            { authorize(orderId = "AUTH-TOK", amount = "1.00", description = "d", redirectScheme = "hipaydemo") },
        ).forEach { call ->
            val controller = newCardController()
            try {
                var cvcAtTokenization: String? = null
                controller.tokenResolver = { cvcAtTokenization = controller.cvc; throw IllegalStateException("vault unreachable") }
                val thrown = runCatching { runBlocking { controller.call() } }.exceptionOrNull()
                assertTrue(thrown is IllegalStateException)
                assertEquals("123", cvcAtTokenization)
                assertEquals("", controller.cvc)
                assertFalse(controller.isProcessing)
                assertTrue(orders.isEmpty())
                assertTrue(controller.authorizations.value.isEmpty())
            } finally {
                controller.dispose()
            }
        }
    }
}
