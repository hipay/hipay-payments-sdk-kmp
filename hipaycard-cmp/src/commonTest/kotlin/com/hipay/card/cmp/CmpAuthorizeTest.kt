// A HiPayException can only be built inside the core: its constructor is internal there.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.hipay.card.cmp

import com.hipay.card.model.CardInfo
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.card.recovery.PendingPaymentStore
import com.hipay.card.store.RawSecureStore
import com.hipay.card.validation.CardNetwork
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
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
 * `authorize()` on the shared controller, new-card branch. No network: the vault,
 * the order and the poll read go through the controller's test seams. The one-click rows need the
 * Keychain and live in the iOS suite.
 */
@OptIn(ExperimentalCoroutinesApi::class)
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

    private val orders = mutableListOf<OrderRequest>()

    /** An in-memory recovery store, so both platforms record alike. */
    private class MemoryRawStore : RawSecureStore {
        var blob: String? = null
        override fun read(): String? = blob
        override fun write(value: String) { blob = value }
        override fun clear() { blob = null }
    }

    private val recovery = PendingPaymentStore(MemoryRawStore(), { 0L })

    private fun TestScope.controller(answer: Transaction = Transaction("completed", status = "116", transactionReference = "800000000001")) =
        CmpCardController(config, scope = CoroutineScope(Dispatchers.Unconfined)).apply {
            cardInfoResolver = { CardInfo() }
            accountNetworksResolver = { setOf(CardNetwork.VISA) }
            tokenResolver = { token }
            orderResolver = { order, _ -> orders += order; answer }
            pollClock = { testScheduler.currentTime }
            recoveryStoreFactory = { recovery }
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
    fun anAuthorizeIsRefusedWhileAPaymentIsInFlight() = runTest {
        val c = controller()
        c.orderResolver = { order, _ ->
            orders += order
            assertEquals(HiPayErrorCode.VALIDATION, assertFailsWith<HiPayException> { c.authorizeOrder() }.code)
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
        c.refreshAuthorization("AUTH-1")
        assertFalse(c.authorizations.value.single().isOpen, "resolved: listed, no longer polled")

        assertTrue(c.acknowledgeAuthorization("AUTH-1"))

        assertEquals(listOf("AUTH-1"), acked, "acknowledged in the store")
        assertTrue(c.authorizations.value.isEmpty())
    }

    @Test
    fun acknowledgeOfAnUnknownOrderIsFalse() = runTest {
        val c = controller()
        c.authorizeOrder()

        assertFalse(c.acknowledgeAuthorization("UNKNOWN"))
        assertEquals("AUTH-1", recovery.unresolvedPayments().single().orderId, "the other entry stays")
    }

    @Test
    fun refreshReadsWithTheAuthorizeSignatureAndUpdatesTheListAtOnce() = runTest {
        val c = controller()
        val reads = mutableListOf<Pair<String, String?>>()
        c.refreshResolver = { orderId, signature -> reads += orderId to signature; resolved }
        c.authorizeOrder(signature = "order-sig")

        val refreshed = c.refreshAuthorization("AUTH-1")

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

        assertNull(c.refreshAuthorization("UNKNOWN"))
        assertTrue(reads.isEmpty(), "no read")
    }

    @Test
    fun aRefusedRefreshThrowsAndKeepsTheEntry() = runTest {
        val c = controller()
        c.refreshResolver = { _, _ -> throw IllegalStateException("401") }
        c.authorizeOrder()

        assertFailsWith<IllegalStateException> { c.refreshAuthorization("AUTH-1") }

        assertTrue(c.authorizations.value.single().isOpen)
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

    // ---- The order, 3DS and lost responses, against pay() ----

    // The same order as pay(), field for field, but the operation.
    @Test
    fun authorizeSendsWhatPaySendsButTheOperation() = runTest {
        val signatures = mutableListOf<String?>()
        val c = controller()
        c.orderResolver = { order, signature -> orders += order; signatures += signature; Transaction("completed", status = "116") }
        c.pay(orderId = "AUTH-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo", signature = "sig")
        c.onHolderChange("JANE DOE"); c.onNumberChange("4111111111111111"); c.onExpiryChange("1231"); c.onCvcChange("123")
        c.authorizeOrder(signature = "sig")

        val (sale, authorization) = orders
        assertEquals(Operation.SALE, sale.operation)
        assertEquals(Operation.AUTHORIZATION, authorization.operation)
        listOf<(OrderRequest) -> Any?>(
            { it.orderId }, { it.amount }, { it.currency }, { it.cardToken }, { it.eci },
            { it.authenticationIndicator }, { it.paymentProduct }, { it.oneClick }, { it.acceptUrl },
        ).forEach { field -> assertEquals(field(sale), field(authorization)) }
        assertEquals(listOf<String?>("sig", "sig"), signatures)
    }

    // A challenge resolves for authorize() exactly as for pay(), on the same simulated answers.
    @Test
    fun threeDSOutcomesMatchPay() = runTest {
        val forwarding = Transaction("forwarding", status = "140", transactionReference = "800000000001", forwardUrl = "https://3ds.example")
        val cases = mapOf(
            "validated" to Pair("hipaydemo://hipay-payments/gateway/orders/AUTH-1/accept", Transaction("completed", status = "116", transactionReference = "800000000001")),
            "abandoned" to Pair(null, Transaction("forwarding", transactionReference = "800000000001")),
            "refused" to Pair("hipaydemo://hipay-payments/gateway/orders/AUTH-1/decline", Transaction("declined", status = "113", transactionReference = "800000000001")),
            "unreadable" to Pair("hipaydemo://hipay-payments/gateway/orders/AUTH-1/decline", null),
        )
        val expected = mapOf(
            "validated" to TransactionState.COMPLETED, "abandoned" to TransactionState.FORWARDING,
            "refused" to TransactionState.DECLINED, "unreadable" to TransactionState.PENDING,
        )
        cases.forEach { (case, answer) ->
            fun CmpCardController.challenged() = apply {
                orderResolver = { order, _ -> orders += order; forwarding }
                challengeResolver = { answer.first }
                transactionResolver = { _, _ -> answer.second ?: throw IllegalStateException("unreadable") }
            }
            val sale = controller().challenged()
                .pay(orderId = "SALE-$case", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
            val authorized = controller().challenged().authorizeOrder()
            assertEquals(expected[case], sale.state, case)
            assertEquals(sale.state, authorized.transaction.state, case)
            assertEquals(sale.status, authorized.transaction.status, case)
        }
    }

    // A lost or 5xx order response: no exception, pending, no reference, and the order is followed.
    @Test
    fun aLostOrFailedOrderResponseIsPendingAndFollowed() = runTest {
        listOf(HiPayErrorCode.NETWORK to null, HiPayErrorCode.SERVER to 503).forEach { (code, status) ->
            val c = controller()
            c.orderResolver = { _, _ -> throw HiPayException(code, "no answer", httpStatus = status) }

            val result = c.authorizeOrder()

            assertEquals(TransactionState.PENDING, result.transaction.state, "$code")
            assertNull(result.transactionReference)
            assertEquals("AUTH-1", c.authorizations.value.single().orderId)
            assertTrue(c.authorizations.value.single().isOpen)
        }
    }

    // pay() keeps its own rule: a 5xx is an answer, thrown as before.
    @Test
    fun aServerErrorOnASaleStillThrows() = runTest {
        val c = controller()
        c.orderResolver = { _, _ -> throw HiPayException(HiPayErrorCode.SERVER, "boom", httpStatus = 503) }

        assertFailsWith<HiPayException> {
            c.pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo")
        }
    }

    // A 4xx refusal proves no order: it is thrown.
    @Test
    fun aRefusedOrderIsThrown() = runTest {
        val c = controller()
        c.orderResolver = { _, _ -> throw HiPayException(HiPayErrorCode.API, "refused", httpStatus = 400, apiCode = 1000) }

        assertFailsWith<HiPayException> { c.authorizeOrder() }
        assertTrue(c.authorizations.value.isEmpty(), "no order exists: nothing to follow")
        assertTrue(recovery.unresolvedPayments().isEmpty(), "nor to recover")
        assertFalse(c.isProcessing)
    }

    // A card the gateway no longer accepts is a refusal too.
    @Test
    fun aCardNoLongerValidIsNotFollowed() = runTest {
        val c = controller()
        c.orderResolver = { _, _ -> throw HiPayException(HiPayErrorCode.CARD_NO_LONGER_VALID, "gone") }

        assertFailsWith<HiPayException> { c.authorizeOrder() }
        assertTrue(c.authorizations.value.isEmpty())
        assertTrue(recovery.unresolvedPayments().isEmpty())
    }

    // A stored token rejected in a 5xx is a refusal, not a lost answer.
    @Test
    fun aTokenRejectedWithAServerErrorIsNotFollowed() = runTest {
        val c = controller()
        c.orderResolver = { _, _ ->
            throw HiPayException(HiPayErrorCode.SERVER, "Unknown Token", httpStatus = 500, apiCode = 3040001)
        }

        assertFailsWith<HiPayException> { c.authorizeOrder() }
        assertTrue(c.authorizations.value.isEmpty())
        assertTrue(recovery.unresolvedPayments().isEmpty())
    }

    // A retry with the same order id after a lost answer: the gateway refuses it as already paid, and
    // the first authorization stays recorded and followed.
    @OptIn(HiPayInternalApi::class)
    @Test
    fun aReusedOrderIdKeepsFollowingTheFirstAuthorization() = runTest {
        val c = controller(answer = Transaction.verificationPending(null))
        c.authorizeOrder()
        recovery.complete("AUTH-1", "800000000001", TransactionState.COMPLETED, "116")
        c.onCvcChange("123")
        c.orderResolver = { _, _ ->
            throw HiPayException(HiPayErrorCode.API, "already paid", httpStatus = 400, apiCode = 3010004)
        }

        val thrown = assertFailsWith<HiPayException> { c.authorizeOrder() }

        assertEquals(3010004, thrown.apiCode)
        assertEquals("AUTH-1", c.authorizations.value.single().orderId)
        val kept = recovery.unresolvedPayments().single()
        assertEquals("116", kept.status)
        assertTrue(kept.referenceKnown)
        assertFalse(c.isProcessing)
    }

    // An order sent without a record is still followed on failure; the store cannot answer for it.
    @Test
    fun aFailedRecordIsStillFollowedOnFailure() = runTest {
        val c = controller()
        c.recoveryStoreFactory = { error("keychain unavailable") }
        c.orderResolver = { _, _ -> throw IllegalStateException("connection torn down mid-flight") }

        assertFailsWith<IllegalStateException> { c.authorizeOrder() }
        assertEquals("AUTH-1", c.authorizations.value.single().orderId)
        assertEquals(HiPayErrorCode.VALIDATION, assertFailsWith<HiPayException> { c.refreshAuthorization("AUTH-1") }.code)
        assertFalse(c.isProcessing, "released after a failed authorize")
    }

    @Test
    fun theListIsNewestFirst() = runTest {
        val c = controller()
        c.authorizeOrder()
        c.onHolderChange("JANE DOE"); c.onNumberChange("4111111111111111"); c.onExpiryChange("1231"); c.onCvcChange("123")
        c.authorize(orderId = "AUTH-2", amount = "2.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(listOf("AUTH-2", "AUTH-1"), c.authorizations.value.map { it.orderId })
    }

    // ---- The token ----

    @Test
    fun aNewCardWithoutSavingIsTokenizedSingleUse() = runTest {
        val multiUse = mutableListOf<Boolean>()
        val c = controller()
        c.tokenResolver = { multiUse += it; token }

        c.authorizeOrder()

        assertEquals(listOf(false), multiUse)
        assertFalse(orders.single().oneClick)
        assertNull(c.lastSaveOutcome, "nothing saved")
    }

    @Test
    fun saveCardTokenizesMultiUseAndReturnsThatToken() = runTest {
        val reusable = CardToken(token = "r".repeat(64), multiUse = 1, brand = "VISA", pan = "411111xxxxxx1111")
        val multiUse = mutableListOf<Boolean>()
        val c = controller()
        c.tokenResolver = { multiUse += it; reusable }

        val result = c.authorize(
            orderId = "AUTH-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo", saveCard = true,
        )

        assertEquals(listOf(true), multiUse)
        assertTrue(orders.single().oneClick)
        assertEquals(reusable.token, result.token)
    }

    @Test
    fun theAuthorizationNeverPrintsItsToken() = runTest {
        val result = controller().authorizeOrder()
        assertFalse(token.token in result.toString())
    }

    // ---- The renamed follow-up calls ----


    // A closed entry is listed with its new final status after a refresh, and is not polled again.
    @Test
    fun aRefreshMovesAClosedEntryBetweenFinalStatuses() = runTest {
        val c = controller()
        var status = "119"
        val reads = mutableListOf<String>()
        c.refreshResolver = { orderId, _ ->
            reads += orderId
            HiPayPendingPayment("AUTH-1", TransactionState.COMPLETED, "1.00", "EUR", 0, true, status, false, true)
        }
        c.authorizeOrder()

        assertEquals("119", c.refreshAuthorization("AUTH-1")?.status)
        status = "118"
        assertEquals("118", c.refreshAuthorization("AUTH-1")?.status)
        val listed = c.authorizations.value.single()
        assertEquals("118", listed.status)
        assertFalse(listed.isOpen)

        val polling = launch { c.pollAuthorizations() }
        advanceTimeBy(60_000)
        assertEquals(2, reads.size, "a closed entry is not polled")
        polling.cancel()
    }

    // The CVV is used by the tokenization and kept until it succeeds; a failed one leaves authorize()
    // exactly where it leaves pay(): every entered field cleared on the way out, the controller free.
    @Test
    fun aFailedTokenizationLeavesTheSameStateAsPay() = runTest {
        listOf<suspend CmpCardController.() -> Unit>(
            { pay(orderId = "SALE-1", amount = "1.00", description = "d", redirectScheme = "hipaydemo") },
            { authorizeOrder() },
        ).forEach { call ->
            val c = controller()
            var cvcAtTokenization: String? = null
            c.tokenResolver = { cvcAtTokenization = c.cvc; throw IllegalStateException("vault unreachable") }

            assertFailsWith<IllegalStateException> { c.call() }

            assertEquals("123", cvcAtTokenization)
            assertEquals("", c.cvc)
            assertFalse(c.isProcessing)
            assertTrue(orders.isEmpty())
        }
    }
}
