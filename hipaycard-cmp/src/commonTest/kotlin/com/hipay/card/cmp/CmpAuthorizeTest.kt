package com.hipay.card.cmp

import com.hipay.card.model.CardInfo
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.card.validation.CardNetwork
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `authorize()` and `tokenize()` on the shared controller, new-card branch. No network: the vault,
 * the order and the poll read go through the controller's test seams. The one-click rows need the
 * Keychain and live in the iOS suite.
 */
@OptIn(HiPayExperimentalApi::class, ExperimentalCoroutinesApi::class)
class CmpAuthorizeTest {

    private val config = HiPayConfig("cmp-authorize-test-user", "pw", Environment.STAGE)
    private val token = CardToken(token = "a".repeat(64), multiUse = 0, brand = "VISA", pan = "411111xxxxxx1111")

    // iOS records into the real Keychain; Android CMP has no store of its own, hence the runCatching.
    @AfterTest
    fun tearDown() {
        runCatching {
            val store = createCmpPendingPaymentStore(config)
            store.unresolvedPayments().forEach { store.acknowledge(it.orderId) }
        }
    }

    private val tokenized = mutableListOf<Boolean>()
    private val orders = mutableListOf<OrderRequest>()

    private fun TestScope.controller(answer: Transaction = Transaction("completed", status = "116", transactionReference = "800000000001")) =
        CmpCardController(config, scope = CoroutineScope(Dispatchers.Unconfined)).apply {
            cardInfoResolver = { CardInfo() }
            accountNetworksResolver = { setOf(CardNetwork.VISA) }
            tokenResolver = { multiUse -> tokenized += multiUse; token }
            orderResolver = { order, _ -> orders += order; answer }
            pollClock = { testScheduler.currentTime }
            onHolderChange("JANE DOE")
            onNumberChange("4111111111111111")
            onExpiryChange("1231")
            onCvcChange("123")
        }

    private suspend fun CmpCardController.authorizeOrder(signature: String? = "sig") = authorize(
        orderId = "AUTH-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo", signature = signature,
    )

    @Test
    fun authorizePlacesAnAuthorizationAndReturnsTheTokenAndReference() = runTest {
        val c = controller()

        val result = c.authorizeOrder()

        val order = orders.single()
        assertEquals(Operation.AUTHORIZATION, order.operation)
        assertEquals(token.token, order.cardToken)
        assertEquals(token.token, result.token)
        assertEquals("800000000001", result.transactionReference)
        assertEquals("116", result.transaction.status)
        assertEquals(TransactionState.COMPLETED, result.transaction.state)
        assertEquals("", c.cvc, "the CVV goes the moment it has been used")
        assertFalse(c.isProcessing)
    }

    @Test
    fun payStillPlacesASale() = runTest {
        val c = controller()

        c.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(Operation.SALE, orders.single().operation)
    }

    @Test
    fun aLostResponseStillReturnsTheTokenWithNoReference() = runTest {
        // What the order call yields once a NETWORK failure has been mapped to indeterminate.
        val c = controller(answer = Transaction.verificationPending(null))

        val result = c.authorizeOrder()

        assertEquals(token.token, result.token)
        assertNull(result.transactionReference)
        assertEquals(TransactionState.PENDING, result.transaction.state)
    }

    @Test
    fun tokenizeReturnsTheTokenWithNoOrderAndClearsTheCvv() = runTest {
        val c = controller()

        val result = c.tokenize(multiUse = true)

        assertEquals(token.token, result.token)
        assertEquals(listOf(true), tokenized)
        assertTrue(orders.isEmpty(), "no order")
        assertEquals("", c.cvc)
        assertFalse(c.isProcessing)
    }

    @Test
    fun anAuthorizeIsRefusedWhileAPaymentIsInFlight() = runTest {
        val c = controller()
        c.orderResolver = { order, _ ->
            orders += order
            assertFailsWith<IllegalStateException> { c.authorizeOrder() }
            assertFailsWith<IllegalStateException> { c.tokenize() }
            Transaction("completed")
        }

        c.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(1, orders.size)
    }

    @Test
    fun pollingReadsTheAuthorizedOrderWithItsSignatureAndUpdatesTheList() = runTest {
        val c = controller()
        val reads = mutableListOf<Pair<String, String?>>()
        val open = HiPayPendingPayment("AUTH-1", TransactionState.PENDING, "1.00", "EUR", 0, true)
        c.refreshResolver = { orderId, signature ->
            reads += orderId to signature
            if (reads.size == 1) open else null
        }
        c.authorizeOrder(signature = "order-sig")
        val polling = launch { c.pollAuthorizations() }

        advanceTimeBy(5_001)
        assertEquals(listOf<Pair<String, String?>>("AUTH-1" to "order-sig"), reads)
        assertEquals("AUTH-1", assertNotNull(c.authorizations.value.singleOrNull()).orderId)

        advanceTimeBy(10_000)
        assertTrue(c.authorizations.value.isEmpty(), "acknowledged elsewhere: gone")
        polling.cancel()
    }

    // ---- acknowledge() / refresh() keep the list in step ----

    private val resolved = HiPayPendingPayment("AUTH-1", TransactionState.COMPLETED, "1.00", "EUR", 0, true)

    @Test
    fun acknowledgeDropsTheOrderAtOnceEvenOnceResolved() = runTest {
        val c = controller()
        val acked = mutableListOf<String>()
        c.acknowledgeResolver = { orderId -> acked += orderId; true }
        c.refreshResolver = { _, _ -> resolved }
        c.authorizeOrder()
        c.refresh("AUTH-1")
        assertFalse(c.authorizations.value.single().isOpen, "resolved: listed, no longer polled")

        assertTrue(c.acknowledge("AUTH-1"))

        assertEquals(listOf("AUTH-1"), acked, "acknowledged in the store")
        assertTrue(c.authorizations.value.isEmpty())
    }

    @Test
    fun refreshReadsWithTheAuthorizeSignatureAndUpdatesTheListAtOnce() = runTest {
        val c = controller()
        val reads = mutableListOf<Pair<String, String?>>()
        c.refreshResolver = { orderId, signature -> reads += orderId to signature; resolved }
        c.authorizeOrder(signature = "order-sig")

        val refreshed = c.refresh("AUTH-1")

        assertEquals(TransactionState.COMPLETED, refreshed?.lastState)
        assertEquals(listOf<Pair<String, String?>>("AUTH-1" to "order-sig"), reads)
        val listed = c.authorizations.value.single()
        assertEquals(TransactionState.COMPLETED, listed.lastState)
        assertFalse(listed.isOpen)
    }

    @Test
    fun refreshOfAnOrderThisControllerDidNotAuthorizeIsNull() = runTest {
        val c = controller()
        val reads = mutableListOf<String>()
        c.refreshResolver = { orderId, _ -> reads += orderId; resolved }

        assertNull(c.refresh("UNKNOWN"))
        assertTrue(reads.isEmpty(), "no read")
    }

    @Test
    fun aRefusedRefreshThrowsAndKeepsTheEntry() = runTest {
        val c = controller()
        c.refreshResolver = { _, _ -> throw IllegalStateException("401") }
        c.authorizeOrder()

        assertFailsWith<IllegalStateException> { c.refresh("AUTH-1") }

        assertTrue(c.authorizations.value.single().isOpen)
    }

    @Test
    fun tokenizeRefusesAnUnpayableCardLikePayAndKeepsTheFields() = runTest {
        val c = controller()
        c.onExpiryChange("12") // incomplete

        val e = assertFailsWith<HiPayException> { c.tokenize() }

        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertTrue(tokenized.isEmpty(), "nothing reached the vault")
        assertEquals("4111111111111111", c.cardNumber)
        assertEquals("123", c.cvc, "tokenization was not attempted")
    }

    @Test
    fun aFailedTokenizationKeepsTheFieldsButNotTheCvv() = runTest {
        val c = controller()
        c.tokenResolver = { throw IllegalStateException("vault unreachable") }

        assertFailsWith<IllegalStateException> { c.tokenize() }

        assertEquals("JANE DOE", c.holder)
        assertEquals("4111111111111111", c.cardNumber)
        assertEquals("", c.cvc)
        assertFalse(c.isProcessing)
    }

    @Test
    fun anAuthorizeThatFailsAfterTheOrderWasSentStillFollowsIt() = runTest {
        val c = controller()
        c.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }
        val reads = mutableListOf<String?>()
        c.refreshResolver = { _, signature -> reads += signature; null }

        assertFailsWith<IllegalStateException> { c.authorizeOrder(signature = "order-sig") }

        val listed = c.authorizations.value.single()
        assertEquals("AUTH-1", listed.orderId)
        assertTrue(listed.isOpen)
        val polling = launch { c.pollAuthorizations() }
        advanceTimeBy(5_001)
        assertEquals(listOf<String?>("order-sig"), reads)
        polling.cancel()
    }

    @Test
    fun anAuthorizeRefusedBeforeTheOrderIsNotFollowed() = runTest {
        val c = controller()
        c.tokenResolver = { throw IllegalStateException("vault unreachable") }

        assertFailsWith<IllegalStateException> { c.authorizeOrder() }

        assertTrue(c.authorizations.value.isEmpty())
    }

    // ---- authorize(token) ----

    private suspend fun CmpCardController.authorizeToken(t: CardToken = token, signature: String? = "sig") = authorize(
        t, orderId = "AUTH-T", amount = "1.00", description = "d", redirectScheme = "hipaydemo", signature = signature,
    )

    @Test
    fun authorizeFromATokenPlacesTheOrderWithoutTokenizingOrTouchingTheFields() = runTest {
        val c = controller()

        val result = c.authorizeToken()

        val order = orders.single()
        assertEquals(Operation.AUTHORIZATION, order.operation)
        assertEquals(token.token, order.cardToken)
        assertEquals("visa", order.paymentProduct)
        assertFalse(order.oneClick)
        assertTrue(tokenized.isEmpty(), "no tokenization")
        assertEquals(token.token, result.token)
        assertEquals("800000000001", result.transactionReference)
        assertEquals("116", result.transaction.status)
        assertEquals("4111111111111111", c.cardNumber)
        assertEquals("123", c.cvc, "the card fields are not this call's")
        assertFalse(c.isProcessing)
        assertEquals("AUTH-T", c.authorizations.value.single().orderId)
    }

    @Test
    fun aMultiUseTokenIsDeclaredOneClickOnItsOwnNetwork() = runTest {
        val c = controller()

        c.authorizeToken(CardToken(token = "m".repeat(64), multiUse = 1, brand = "MASTERCARD"))

        assertTrue(orders.single().oneClick)
        assertEquals("mastercard", orders.single().paymentProduct)
    }

    @Test
    fun aTokenWithAnUnknownBrandIsRefusedBeforeAnyOrder() = runTest {
        val c = controller()

        val e = assertFailsWith<HiPayException> { c.authorizeToken(CardToken(token = "u".repeat(64), brand = "future-brand")) }

        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertTrue(orders.isEmpty())
        assertTrue(c.authorizations.value.isEmpty())
        assertFalse(c.isProcessing)
    }

    @Test
    fun aBlankTokenIsRefusedBeforeAnythingIsRecordedOrSent() = runTest {
        val c = controller()

        val e = assertFailsWith<HiPayException> { c.authorizeToken(CardToken(token = " ", brand = "VISA")) }

        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertTrue(orders.isEmpty())
        assertTrue(c.authorizations.value.isEmpty())
        assertFalse(c.isProcessing)
    }

    @Test
    fun aTokenAuthorizeIsRefusedWhileAPaymentIsInFlight() = runTest {
        val c = controller()
        c.orderResolver = { order, _ ->
            orders += order
            assertFailsWith<IllegalStateException> { c.authorizeToken() }
            Transaction("completed")
        }

        c.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(1, orders.size)
    }

    @Test
    fun aTokenAuthorizeThatFailsAfterTheOrderWasSentStillFollowsIt() = runTest {
        val c = controller()
        c.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }
        val reads = mutableListOf<String?>()
        c.refreshResolver = { _, signature -> reads += signature; null }

        assertFailsWith<IllegalStateException> { c.authorizeToken(signature = "order-sig") }

        assertTrue(c.authorizations.value.single().isOpen)
        val polling = launch { c.pollAuthorizations() }
        advanceTimeBy(5_001)
        assertEquals(listOf<String?>("order-sig"), reads)
        polling.cancel()
    }

    // ---- the payer's co-badge choice at tokenize() ----

    // A CB/Visa card offered as CB (default) then Visa; the vault reports it as CB.
    private val cbToken = CardToken(token = "c".repeat(64), multiUse = 0, brand = "CB")

    // Built from scratch: the account ceiling is asked once per controller, so it must allow CB from the start.
    private fun TestScope.coBadgedController() = CmpCardController(config, scope = CoroutineScope(Dispatchers.Unconfined)).apply {
        cardInfoResolver = { CardInfo(brand = "VISA", domesticNetwork = "cb") }
        accountNetworksResolver = { CardNetwork.entries.toSet() }
        tokenResolver = { cbToken }
        orderResolver = { order, _ -> orders += order; Transaction("completed", status = "116", transactionReference = "800000000001") }
        pollClock = { testScheduler.currentTime }
        onHolderChange("JANE DOE")
        onNumberChange("4484120000000029")
        onExpiryChange("1231")
        onCvcChange("123")
        assertEquals(CardNetwork.CB, selectedNetwork)
        selectNetwork(CardNetwork.VISA)
    }

    @Test
    fun theNetworkChosenAtTokenizeIsTheProductOfThatTokensOrder() = runTest {
        val c = coBadgedController()

        val t = c.tokenize()
        c.authorizeToken(t)

        assertEquals("visa", orders.single().paymentProduct)
    }

    @Test
    fun aForeignTokenOfTheSameBrandKeepsTheBrandMapping() = runTest {
        val c = coBadgedController()

        c.tokenize()
        c.authorizeToken(CardToken(token = "f".repeat(64), brand = "CB"))

        assertEquals("cb", orders.single().paymentProduct)
    }

    @Test
    fun theChoiceIsSpentByOneOrder() = runTest {
        val c = coBadgedController()

        val t = c.tokenize()
        c.authorizeToken(t)
        c.authorize(t, orderId = "AUTH-T2", amount = "1.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(listOf("visa", "cb"), orders.map { it.paymentProduct })
    }
}
