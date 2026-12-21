package com.hipay.card.applepay

import com.hipay.card.recovery.FakeRawSecureStore
import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.card.recovery.PendingPaymentStore
import com.hipay.card.recovery.pendingPaymentNamespace
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.threeds.ThreeDSLauncher
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.http.parseUrlEncodedParameters
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The Apple Pay authorization step, without PassKit: the order it places, what it records, and the
 * outcome for each gateway answer, a lost or failed response, a step-up and the 20 s budget.
 */
class DeferredCaptureAuthorizationTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.hipay.demo",
        privateKeyPassword = "p12pass",
        merchantDisplayName = "MyShop",
    )
    private val order = ApplePayOrder(
        orderId = "AP-1",
        amount = "12.00",
        currency = "EUR",
        countryCode = "FR",
        description = "d",
        redirectScheme = "hipaydemo",
        signature = "sig",
    )

    private val store = PendingPaymentStore(FakeRawSecureStore(), { 1_000L })
    private val requests = mutableListOf<HttpRequestData>()

    /** Every API call, in order: "tokenize", "order" or "read". */
    private val calls = mutableListOf<String>()

    private class FakeLauncher(private val callbackUrl: String? = null) : ThreeDSLauncher {
        var launches = 0
        override fun launchInApp(url: String, callbackScheme: String, onResult: (String?) -> Unit) {
            launches++
            onResult(callbackUrl)
        }
    }

    private fun TestScope.coordinator(
        orderJson: String = orderJson("completed", "116"),
        orderStatus: HttpStatusCode = HttpStatusCode.OK,
        orderFailure: Throwable? = null,
        orderDelayMs: Long = 0,
        readJson: String = readJson("completed", "116"),
        onOrder: () -> Unit = {},
    ): WalletCoordinator {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    requests += request
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("apple-pay/token.json") -> {
                            calls += "tokenize"
                            respond("{\"token\":\"tok-123\",\"brand\":\"visa\"}", HttpStatusCode.OK, json)
                        }
                        path.endsWith("/order") -> {
                            calls += "order"
                            onOrder()
                            if (orderDelayMs > 0) delay(orderDelayMs)
                            orderFailure?.let { throw it }
                            respond(orderJson, orderStatus, json)
                        }
                        path.contains("/transaction") -> {
                            calls += "read"
                            respond(readJson, HttpStatusCode.OK, json)
                        }
                        else -> {
                            // The SDK's own telemetry is not part of the payment's call sequence.
                            if (!path.endsWith("/checkout-data")) calls += path
                            respond("", HttpStatusCode.OK)
                        }
                    }
                }
            },
        )
        return WalletCoordinator(config, engine)
    }

    private fun recovery(open: () -> PendingPaymentStore = { store }) = WalletRecovery(open, Dispatchers.Unconfined)

    private fun TestScope.authorization(
        coordinator: WalletCoordinator = coordinator(),
        launcher: ThreeDSLauncher = FakeLauncher(),
        recovery: WalletRecovery = recovery(),
        applePayCfg: HiPayApplePayConfig = applePayConfig,
    ) = DeferredCaptureAuthorization(
        coordinator, coordinator.threeDSResolver(applePayCfg, launcher), applePayCfg, order, recovery,
    )

    private fun orderJson(state: String, status: String, forwardUrl: String? = null) = buildString {
        append("{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"")
        if (forwardUrl != null) append(",\"forwardUrl\":\"$forwardUrl\"")
        append("}")
    }

    private fun readJson(state: String, status: String) =
        "{\"transaction\":{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"}}"

    private suspend fun HttpRequestData.form(): Parameters = body.toByteArray().decodeToString().parseUrlEncodedParameters()

    private suspend fun orderForm() = requests.single { it.url.encodedPath.endsWith("/order") }.form()

    private fun entry(): HiPayPendingPayment = store.unresolvedPayments().single()

    // The order: an Authorization with the nominal wallet fields, from a single-use token.
    @Test
    fun authorizationOrder_eci7_indicator0_noMultiUse_noTokenUpdate() = runTest {
        val verdict = authorization().authorize(PAYMENT_DATA)

        val order = orderForm()
        assertEquals("Authorization", order["operation"])
        assertEquals("7", order["eci"])
        assertEquals("0", order["authentication_indicator"])
        assertEquals("tok-123", order["cardtoken"])
        assertNull(order["one_click"])
        assertNull(order["recurring_payment"])
        val tokenize = requests.first().form()
        assertNull(tokenize["multi_use"])
        // Tokenize then order, nothing else: no token update.
        assertEquals(listOf("tokenize", "order"), calls)
        assertTrue(verdict.succeeded)
    }

    @Test
    fun theSaleStillSendsSale() = runTest {
        coordinator().pay(PAYMENT_DATA, applePayConfig, order)
        assertEquals("Sale", orderForm()["operation"])
    }

    // Authorized (116): completed, and the entry stays open for the backend's capture.
    @Test
    fun authorized_completed_entryRecordedAndOpen() = runTest {
        val verdict = authorization().authorize(PAYMENT_DATA)

        val completed = assertIs<ApplePayPaymentResult.Completed>(verdict.outcome)
        assertEquals("116", completed.transaction.status)
        assertEquals("800000000001", completed.transaction.transactionReference)
        val entry = entry()
        assertEquals("AP-1", entry.orderId)
        assertTrue(entry.isAuthorization)
        assertTrue(entry.isOpen)
        assertEquals("116", entry.status)
        assertTrue(entry.referenceKnown)
    }

    @Test
    fun declined_sheetFails_entryClosed() = runTest {
        val verdict = authorization(coordinator(orderJson("declined", "113"))).authorize(PAYMENT_DATA)

        assertFalse(verdict.succeeded)
        assertIs<ApplePayPaymentResult.Declined>(verdict.outcome)
        assertFalse(entry().isOpen)
        assertEquals("113", entry().status)
    }

    // A lost response says nothing about the order: pending with the order id, its entry open.
    @Test
    fun lostResponse_pending_noReference_entryOpen() = runTest {
        val verdict = authorization(coordinator(orderFailure = RuntimeException("connection lost"))).authorize(PAYMENT_DATA)

        val pending = assertIs<ApplePayPaymentResult.Pending>(verdict.outcome)
        assertEquals("AP-1", pending.orderId)
        assertNull(pending.transaction.transactionReference)
        assertTrue(entry().isOpen)
        assertFalse(entry().referenceKnown)
    }

    // A 5xx may hide an order as much as a lost response.
    @Test
    fun serverError_pending_entryOpen() = runTest {
        val verdict = authorization(coordinator(orderJson = "", orderStatus = HttpStatusCode.InternalServerError))
            .authorize(PAYMENT_DATA)

        assertEquals(TransactionState.PENDING, assertIs<ApplePayPaymentResult.Pending>(verdict.outcome).transaction.state)
        assertTrue(entry().isOpen)
    }

    // A 4xx refusal proves no order: it is an error, not an outcome, and its entry goes.
    @Test
    fun clientRefusal_throws() = runTest {
        val refused = coordinator(
            orderJson = "{\"code\":1000,\"message\":\"refused\"}",
            orderStatus = HttpStatusCode.BadRequest,
        )
        assertFailsWith<HiPayException> { authorization(refused).authorize(PAYMENT_DATA) }
        assertTrue(store.unresolvedPayments().isEmpty(), "no order exists: nothing left to follow")
    }

    // A retry with the same order id after a lost answer: refused as already paid, the error is
    // thrown and the first authorization's entry stays as it was.
    @OptIn(HiPayInternalApi::class)
    @Test
    fun reusedOrderId_throws_firstEntryKept() = runTest {
        authorization(coordinator(orderFailure = RuntimeException("connection lost"))).authorize(PAYMENT_DATA)
        store.complete("AP-1", "800000000001", TransactionState.COMPLETED, "116")
        val alreadyPaid = coordinator(
            orderJson = "{\"code\":3010004,\"message\":\"This order has already been paid\"}",
            orderStatus = HttpStatusCode.BadRequest,
        )

        val thrown = assertFailsWith<HiPayException> { authorization(alreadyPaid).authorize(PAYMENT_DATA) }

        assertEquals(3010004, thrown.apiCode)
        assertEquals("116", entry().status)
        assertTrue(entry().isOpen)
        assertTrue(entry().referenceKnown)
    }

    // The step-up after the sheet: the challenge runs, the read decides, and the store records it.
    @Test
    fun stepUp_validated_completed116_recorded() = runTest {
        val launcher = FakeLauncher()
        val verdict = authorization(coordinator(FORWARDING), launcher).authorize(PAYMENT_DATA)

        assertTrue(verdict.succeeded)
        assertNull(verdict.outcome)
        val stepUp = assertNotNull(verdict.stepUp)
        assertEquals(0, launcher.launches, "never over the sheet")
        assertEquals("116", assertIs<ApplePayPaymentResult.Completed>(stepUp.resolve()).transaction.status)
        assertEquals(1, launcher.launches)
        assertEquals(TransactionState.COMPLETED, entry().lastState)
        assertTrue(entry().isOpen)
    }

    @Test
    fun stepUp_abandoned_notCompleted() = runTest {
        val abandoned = "{\"transaction\":{\"state\":\"forwarding\",\"transactionReference\":\"800000000001\"}}"
        val verdict = authorization(coordinator(FORWARDING, readJson = abandoned)).authorize(PAYMENT_DATA)

        assertIs<ApplePayPaymentResult.NotCompleted>(assertNotNull(verdict.stepUp).resolve())
    }

    @Test
    fun stepUp_refused_declined_entryClosed() = runTest {
        val verdict = authorization(coordinator(FORWARDING, readJson = readJson("declined", "113"))).authorize(PAYMENT_DATA)

        assertIs<ApplePayPaymentResult.Declined>(assertNotNull(verdict.stepUp).resolve())
        assertFalse(entry().isOpen)
    }

    @Test
    fun stepUp_unreadable_pending_entryOpen() = runTest {
        val verdict = authorization(coordinator(FORWARDING, readJson = "not json")).authorize(PAYMENT_DATA)

        val stepUp = assertNotNull(verdict.stepUp)
        val pending = assertIs<ApplePayPaymentResult.Pending>(stepUp.resolve())
        assertEquals("AP-1", pending.orderId)
        assertTrue(entry().isOpen)
        assertEquals("AP-1", assertIs<ApplePayPaymentResult.Pending>(stepUp.unresolved()).orderId)
    }

    // Past the 20 s budget the order may exist: pending, the sheet completed as a failure, entry open.
    @Test
    fun budget_pending_entryOpen() = runTest {
        val verdict = authorization(coordinator(orderDelayMs = 25_000)).authorize(PAYMENT_DATA)

        assertFalse(verdict.succeeded)
        assertEquals(20_000, currentTime)
        assertEquals("AP-1", assertIs<ApplePayPaymentResult.Pending>(verdict.outcome).orderId)
        assertTrue(entry().isOpen)
    }

    // A closed sheet: cancelled, no call, nothing recorded.
    @Test
    fun sheetClosed_cancelled_nothingCalledNorRecorded() = runTest {
        val authorization = authorization()

        assertSame(ApplePayPaymentResult.Cancelled, authorization.cancelled())
        assertEquals("AP-1", assertIs<ApplePayPaymentResult.Pending>(authorization.interrupted()).orderId)
        assertTrue(calls.isEmpty())
        assertTrue(store.unresolvedPayments().isEmpty())
    }

    @Test
    fun unreadablePaymentData_nothingCalledNorRecorded() = runTest {
        assertFailsWith<HiPayException> { authorization().authorize(null) }
        assertTrue(calls.isEmpty())
        assertTrue(store.unresolvedPayments().isEmpty())
    }

    // Recovery is a convenience: a store that cannot open or write never fails the authorization.
    @Test
    fun aStoreFailureNeverFailsTheAuthorization() = runTest {
        val unopenable = authorization(recovery = recovery { error("keychain unavailable") }).authorize(PAYMENT_DATA)
        assertIs<ApplePayPaymentResult.Completed>(unopenable.outcome)

        val unwritable = PendingPaymentStore(FakeRawSecureStore(failWrite = true), { 1_000L })
        val verdict = authorization(recovery = recovery { unwritable }).authorize(PAYMENT_DATA)
        assertIs<ApplePayPaymentResult.Completed>(verdict.outcome)
    }

    // The dedicated Apple Pay account places the order and is the one whose store records it.
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun theDedicatedAccountPlacesAndRecordsTheAuthorization() = runTest {
        val cfg = HiPayApplePayConfig(
            merchantIdentifier = "m", privateKeyPassword = "p12pass", merchantDisplayName = "MyShop",
            applePayUsername = "apuser",
        )
        val account = hiPayApplePayAccountConfig(config, cfg)
        assertEquals("apuser", account.username)
        assertEquals("pass", account.password)
        assertSame(config, hiPayApplePayAccountConfig(config, applePayConfig))
        assertSame(config, hiPayApplePayAccountConfig(config, applePayConfig.copyWithUsername("  ")))
        assertTrue(pendingPaymentNamespace(account) != pendingPaymentNamespace(config))

        authorization(applePayCfg = cfg).authorize(PAYMENT_DATA)

        val orderRequest = requests.single { it.url.encodedPath.endsWith("/order") }
        assertEquals("HS " + Base64.encode("apuser:sig".encodeToByteArray()), orderRequest.headers[HttpHeaders.Authorization])
    }

    /**
     * Runs inline until [slow] is set, then on a real thread: while the test waits on it, the virtual
     * clock jumps to the next deadline, which is how a budget expiring right after the answer looks.
     */
    private class LateDispatcher : CoroutineDispatcher() {
        var slow = false
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = slow
        override fun dispatch(context: CoroutineContext, block: Runnable) = Dispatchers.Default.dispatch(context, block)
    }

    // The answer arrived: the budget running out while it is written must not drop it.
    @Test
    fun aLateBudgetNeverDropsAKnownAnswer() = runTest {
        val dispatcher = LateDispatcher()
        val raw = FakeRawSecureStore()
        val slowStore = PendingPaymentStore(raw, { 1_000L })
        val recovery = WalletRecovery({ slowStore }, dispatcher)
        // The record has been written once the order is sent; from then on, writes are slow.
        val coordinator = coordinator(orderJson("declined", "113"), onOrder = { dispatcher.slow = true })
        val authorization = DeferredCaptureAuthorization(
            coordinator, coordinator.threeDSResolver(applePayConfig, FakeLauncher()), applePayConfig, order, recovery,
        )
        val verdict = authorization.authorize(PAYMENT_DATA)

        assertIs<ApplePayPaymentResult.Declined>(verdict.outcome)
        val entry = slowStore.unresolvedPayments().single()
        assertFalse(entry.isOpen, "the refusal was written despite the deadline")
        assertEquals("113", entry.status)
    }

    private fun HiPayApplePayConfig.copyWithUsername(username: String) = HiPayApplePayConfig(
        merchantIdentifier = merchantIdentifier,
        privateKeyPassword = privateKeyPassword,
        merchantDisplayName = merchantDisplayName,
        applePayUsername = username,
    )

    @Test
    fun theResultCarriesNoToken() {
        val result = HiPayApplePayAuthorization(ApplePayPaymentResult.Cancelled)
        assertEquals("HiPayApplePayAuthorization(result=Cancelled)", result.toString())
    }

    private companion object {
        const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
        val FORWARDING = "{\"state\":\"forwarding\",\"status\":\"140\",\"transactionReference\":\"800000000001\"," +
            "\"forwardUrl\":\"https://stage-secure.example/3ds\"}"
    }
}
