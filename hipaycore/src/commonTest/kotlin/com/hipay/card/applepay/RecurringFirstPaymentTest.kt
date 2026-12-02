package com.hipay.card.applepay

import com.hipay.card.recurring.RecurringBilling
import com.hipay.card.recurring.RecurringInterval
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.TrialBilling
import com.hipay.card.recurring.resolveRecurringTerms
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.OrderOptions
import com.hipay.core.gateway.model.TransactionState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.http.parseUrlEncodedParameters
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first payment of an immediate subscription, placed by the SDK after the reusable token: a Sale
 * with `recurring_payment=1` on the same account, its outcome decided on the transaction state, and the
 * mandate the backend needs for the next instalments. One test per row of the spec's I/O matrix.
 */
class RecurringFirstPaymentTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.hipay.demo",
        privateKeyPassword = "p12pass",
        merchantDisplayName = "MyShop",
    )
    private val today = "2026-10-20"

    /** Every call, in order: "tokenize", "update" or "order". Monitoring traffic is ignored. */
    private val calls = mutableListOf<String>()
    private val requests = mutableListOf<HttpRequestData>()

    private fun coordinator(
        tokenJson: String = tokenJson(),
        tokenStatus: HttpStatusCode = HttpStatusCode.OK,
        orderJson: String = orderJson("completed", "118"),
        orderStatus: HttpStatusCode = HttpStatusCode.OK,
        orderLost: Boolean = false,
        orderDelayMs: Long = 0,
    ): WalletCoordinator {
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                path.endsWith("apple-pay/token.json") -> {
                    calls += "tokenize"; requests += request
                    respond(tokenJson, tokenStatus, json)
                }
                path.endsWith("token/update") -> {
                    calls += "update"; requests += request
                    respond("{\"multi_use\":1}", HttpStatusCode.OK, json)
                }
                path.endsWith("/order") -> {
                    calls += "order"; requests += request
                    if (orderDelayMs > 0) delay(orderDelayMs)
                    if (orderLost) throw IllegalStateException("connection reset")
                    respond(orderJson, orderStatus, json)
                }
                else -> respond("", HttpStatusCode.OK)
            }
        }
        return WalletCoordinator(config, engine)
    }

    private fun tokenJson(multiUse: Int = 1, brand: String = "visa", domesticNetwork: String? = null) = buildString {
        append("{\"token\":\"tok-123\",\"request_id\":\"7\",\"multi_use\":$multiUse,\"brand\":\"$brand\",")
        if (domesticNetwork != null) append("\"domestic_network\":\"$domesticNetwork\",")
        append("\"pan\":\"411111xxxxxx1111\",\"card_expiry_month\":\"12\",\"card_expiry_year\":\"2028\"}")
    }

    private fun orderJson(state: String, status: String) =
        "{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"}"

    private fun terms(
        plan: RecurringPlan = RecurringPlan.SIMPLE,
        startDate: String? = null,
        endDate: String? = null,
        trialBilling: TrialBilling? = null,
        amount: String = "9.99",
        currency: String = "EUR",
    ): ResolvedRecurringTerms = resolveRecurringTerms(
        RecurringTerms(
            plan,
            "Abonnement Demo HiPay",
            RecurringBilling("Abonnement Demo HiPay", amount, RecurringInterval.MONTH, 1, startDate, endDate),
            trialBilling,
            "https://demo.hipay.com/abonnement",
            "https://demo.hipay.com/notify",
            null,
        ),
        currency,
        today,
    )

    private fun order(amount: String = "9.99", currency: String = "EUR") = ApplePayOrder(
        orderId = "AP-1",
        amount = amount,
        currency = currency,
        countryCode = "FR",
        description = "d",
        redirectScheme = "hipaydemo",
        signature = "sig",
    )

    private suspend fun firstPayment(
        coordinator: WalletCoordinator,
        terms: ResolvedRecurringTerms = terms(),
        order: ApplePayOrder = order(),
        cfg: HiPayApplePayConfig = applePayConfig,
    ) = coordinator.payFirstRecurring(PAYMENT_DATA, cfg, order, terms)

    private suspend fun HttpRequestData.form(): Parameters =
        body.toByteArray().decodeToString().parseUrlEncodedParameters()

    private fun orderRequest() = requests[calls.indexOf("order")]

    private fun assertMandate(mandate: RecurringMandate, paymentProduct: String = "visa", reference: String? = "800000000001") {
        assertEquals("tok-123", mandate.token)
        assertEquals("visa", mandate.brand)
        assertNull(mandate.domesticNetwork)
        assertEquals(paymentProduct, mandate.paymentProduct)
        assertEquals("411111xxxxxx1111", mandate.pan)
        assertEquals("12", mandate.expiryMonth)
        assertEquals("2028", mandate.expiryYear)
        assertEquals(reference, mandate.transactionReference)
        // An immediate plan starts on the day of the enrolment and has no trial.
        assertEquals("2026-10-20", mandate.regularStartDate)
        assertNull(mandate.trialStartDate)
        assertNull(mandate.trialEndDate)
    }

    /** The error carries [code] and echoes neither the token nor a response body. */
    private fun assertFailure(code: HiPayErrorCode, e: HiPayException) {
        assertEquals(code, e.code)
        val text = generateSequence<Throwable>(e) { it.cause }.joinToString { it.message.orEmpty() }
        assertFalse(text.contains("tok-123"), "the error echoes the token")
        assertFalse(text.contains("411111"), "the error echoes a response body")
    }

    // --- Accepted -------------------------------------------------------------------------------

    @Test
    fun accepted_simplePlanCompleted_transactionAndMandate() = runTest {
        listOf("118", "117").forEach { status ->
            calls.clear(); requests.clear()
            val result = firstPayment(coordinator(orderJson = orderJson("completed", status)))

            assertEquals(listOf("tokenize", "order"), calls)
            val accepted = assertIs<RecurringFirstPaymentResult.Accepted>(result)
            assertEquals(status, accepted.transaction.status)
            assertEquals(TransactionState.COMPLETED, accepted.transaction.state)
            assertMandate(accepted.mandate)
        }
    }

    // The exact Sale sent: the nominal Apple Pay order plus recurring_payment=1, never one_click.
    @Test
    fun accepted_orderFieldsAreTheNominalOnesPlusRecurringPayment() = runTest {
        firstPayment(coordinator(tokenJson = tokenJson(multiUse = 0)))

        assertEquals(listOf("tokenize", "update", "order"), calls)
        val order = orderRequest().form()
        // The User-Agent field exists only where the platform provides one.
        assertEquals(
            setOf(
                "orderid", "payment_product", "operation", "amount", "currency", "description", "language",
                "accept_url", "decline_url", "pending_url", "exception_url", "cancel_url", "source",
                "cardtoken", "eci", "authentication_indicator", "recurring_payment",
            ),
            order.names() - "http_user_agent",
        )
        assertEquals("AP-1", order["orderid"])
        assertEquals("visa", order["payment_product"])
        assertEquals("Sale", order["operation"])
        assertEquals("9.99", order["amount"])
        assertEquals("EUR", order["currency"])
        assertEquals("tok-123", order["cardtoken"])
        assertEquals("7", order["eci"])
        assertEquals("0", order["authentication_indicator"])
        assertEquals("1", order["recurring_payment"])
        assertNull(order["one_click"])
        assertEquals("hipaydemo://hipay-payments/gateway/orders/AP-1/accept", order["accept_url"])
    }

    // A JPY Sale sends its ISO amount, with no decimals, exactly as typed.
    @Test
    fun accepted_jpy_orderAmountSentAsTyped() = runTest {
        val result = firstPayment(coordinator(), terms = terms(amount = "1200", currency = "JPY"), order = order("1200", "JPY"))

        assertIs<RecurringFirstPaymentResult.Accepted>(result)
        val order = orderRequest().form()
        assertEquals("1200", order["amount"])
        assertEquals("JPY", order["currency"])
    }

    // The integrator's order options reach the Sale, next to recurring_payment=1.
    @Test
    fun accepted_orderOptionsReachTheOrderBody() = runTest {
        val options = OrderOptions.Builder()
            .notifyUrl("https://backend.example/notify")
            .custom("website_id", "STWAK4897048")
            .build()

        firstPayment(coordinator(), order = order().withOptions(options))

        val form = orderRequest().form()
        assertEquals("https://backend.example/notify", form["notify_url"])
        assertEquals("STWAK4897048", form["website_id"])
        assertEquals("1", form["recurring_payment"])
    }

    // The decision is on the state: a status the SDK does not expect changes nothing.
    @Test
    fun outcome_decidedOnTheStateNotTheStatus() = runTest {
        assertIs<RecurringFirstPaymentResult.Accepted>(firstPayment(coordinator(orderJson = orderJson("completed", "116"))))
        assertIs<RecurringFirstPaymentResult.Declined>(firstPayment(coordinator(orderJson = orderJson("declined", "118"))))
    }

    // Token and order go through the dedicated Apple Pay account when it is configured.
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun accepted_sameAccountForTokenAndOrder() = runTest {
        val cfg = HiPayApplePayConfig(
            merchantIdentifier = "m", privateKeyPassword = "p12pass", merchantDisplayName = "MyShop",
            applePayUsername = "apuser",
        )
        firstPayment(coordinator(tokenJson = tokenJson(multiUse = 0)), cfg = cfg)

        // The vault calls authenticate with the password; the order with the integrator's signature,
        // on the same account.
        val basic = "Basic " + Base64.encode("apuser:pass".encodeToByteArray())
        val signed = "HS " + Base64.encode("apuser:sig".encodeToByteArray())
        assertEquals(listOf(basic, basic, signed), requests.map { it.headers[HttpHeaders.Authorization] })
    }

    // --- Bounded immediate ----------------------------------------------------------------------

    @Test
    fun boundedImmediate_completed_accepted() = runTest {
        val result = firstPayment(coordinator(), terms(RecurringPlan.BOUNDED, endDate = "2027-09-20"))

        assertMandate(assertIs<RecurringFirstPaymentResult.Accepted>(result).mandate)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    // --- Declined -------------------------------------------------------------------------------

    @Test
    fun declined_noMandate() = runTest {
        val result = firstPayment(coordinator(orderJson = orderJson("declined", "113")))

        val declined = assertIs<RecurringFirstPaymentResult.Declined>(result)
        assertEquals("113", declined.transaction.status)
    }

    // --- Pending --------------------------------------------------------------------------------

    @Test
    fun pending_orderIdAndMandate() = runTest {
        val result = firstPayment(coordinator(orderJson = orderJson("pending", "112")))

        val pending = assertIs<RecurringFirstPaymentResult.Pending>(result)
        assertEquals("AP-1", pending.orderId)
        assertEquals("800000000001", pending.transaction?.transactionReference)
        assertMandate(pending.mandate)
    }

    // --- Response lost --------------------------------------------------------------------------

    // The customer may have been charged: pending, with the order id and the mandate, no reference.
    @Test
    fun responseLost_pendingWithOrderIdAndMandate() = runTest {
        val result = firstPayment(coordinator(orderLost = true))

        val pending = assertIs<RecurringFirstPaymentResult.Pending>(result)
        assertEquals("AP-1", pending.orderId)
        assertNull(pending.transaction)
        assertMandate(pending.mandate, reference = null)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    // --- Gateway error --------------------------------------------------------------------------

    // A structured refusal or a 4xx: the gateway refused the order, the error stands, no mandate.
    @Test
    fun gatewayRefusal_exceptionUnchanged_noMandate() = runTest {
        listOf(
            Triple(ECHOING_ERROR, HttpStatusCode.BadRequest, HiPayErrorCode.API),
            Triple("", HttpStatusCode.BadRequest, HiPayErrorCode.CLIENT),
        ).forEach { (body, status, code) ->
            calls.clear(); requests.clear()
            val e = assertFailsWith<HiPayException> {
                firstPayment(coordinator(orderJson = body, orderStatus = status))
            }
            assertFailure(code, e)
            assertEquals(listOf("tokenize", "order"), calls)
        }
    }

    // A 5xx or an unreadable answer after the order was sent: the Sale may exist, so pending with the mandate.
    @Test
    fun serverErrorOrUnusableAnswer_pendingWithOrderIdAndMandate() = runTest {
        listOf(
            ECHOING_ERROR to HttpStatusCode.InternalServerError,
            "" to HttpStatusCode.BadGateway,
            "not json" to HttpStatusCode.OK,
        ).forEach { (body, status) ->
            calls.clear(); requests.clear()
            val result = firstPayment(coordinator(orderJson = body, orderStatus = status))

            val pending = assertIs<RecurringFirstPaymentResult.Pending>(result)
            assertEquals("AP-1", pending.orderId)
            assertNull(pending.transaction)
            assertMandate(pending.mandate, reference = null)
            assertEquals(listOf("tokenize", "order"), calls)
        }
    }

    // --- 3DS requested --------------------------------------------------------------------------

    @Test
    fun forwarding_transactionAndMandateReturnedUnresolved() = runTest {
        val result = firstPayment(coordinator(orderJson = orderJson("forwarding", "140")))

        val forwarding = assertIs<RecurringFirstPaymentResult.ChallengeRequired>(result)
        assertEquals(TransactionState.FORWARDING, forwarding.transaction.state)
        assertMandate(forwarding.mandate)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    // A gateway-reported error state: not completed, no mandate.
    @Test
    fun errorState_notCompleted_noMandate() = runTest {
        val result = firstPayment(coordinator(orderJson = orderJson("error", "0")))

        assertEquals(TransactionState.ERROR, assertIs<RecurringFirstPaymentResult.NotCompleted>(result).transaction.state)
    }

    // --- Deadline -------------------------------------------------------------------------------

    // The mandate is prepared before the order: a deadline during the order leaves it with the caller,
    // and the cancellation propagates for the caller to map.
    @Test
    fun deadlineDuringTheOrder_callerHoldsTheMandate_cancellationPropagates() = runTest {
        val coordinator = coordinator(orderDelayMs = 2_000)
        val mandate = coordinator.prepareFirstRecurring(PAYMENT_DATA, applePayConfig, order(), terms())

        assertFailsWith<TimeoutCancellationException> {
            withTimeout(1_000) { coordinator.placeFirstRecurring(applePayConfig, order(), mandate) }
        }
        assertMandate(mandate, reference = null)
    }

    // --- Wrong plan -----------------------------------------------------------------------------

    @Test
    fun wrongPlan_nothingCalled_validationNamingThePlan() = runTest {
        listOf(
            "deferred" to terms(RecurringPlan.DEFERRED, startDate = "2026-11-15"),
            "trial" to terms(RecurringPlan.TRIAL, trialBilling = TrialBilling("Trial", "0", RecurringInterval.MONTH, 1)),
            "bounded" to terms(RecurringPlan.BOUNDED, startDate = "2026-11-15", endDate = "2027-10-15"),
        ).forEach { (name, terms) ->
            val e = assertFailsWith<HiPayException> { firstPayment(coordinator(), terms) }
            assertEquals(HiPayErrorCode.VALIDATION, e.code)
            assertEquals(
                "Apple Pay recurring: a $name plan is not an immediate plan; no first payment is placed",
                e.message,
            )
        }
        assertTrue(calls.isEmpty())
    }

    // --- Amount mismatch ------------------------------------------------------------------------

    @Test
    fun amountMismatch_nothingCalled_validation() = runTest {
        val e = assertFailsWith<HiPayException> { firstPayment(coordinator(), order = order(amount = "12.00")) }

        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: order.amount must equal the total due today", e.message)
        assertTrue(calls.isEmpty())
    }

    // --- Token fails ----------------------------------------------------------------------------

    @Test
    fun tokenFails_noOrder_thatError() = runTest {
        val e = assertFailsWith<HiPayException> {
            firstPayment(coordinator(tokenJson = ECHOING_ERROR, tokenStatus = HttpStatusCode.InternalServerError))
        }
        assertFailure(HiPayErrorCode.SERVER, e)
        assertEquals(listOf("tokenize"), calls)
    }

    // --- Co-badged card -------------------------------------------------------------------------

    // The order goes on the domestic network; the mandate keeps the brand and names that network.
    @Test
    fun coBadged_orderOnTheDomesticNetwork_mandateKeepsBoth() = runTest {
        val result = firstPayment(coordinator(tokenJson = tokenJson(brand = "visa", domesticNetwork = "cb")))

        assertEquals("cb", orderRequest().form()["payment_product"])
        val mandate = assertIs<RecurringFirstPaymentResult.Accepted>(result).mandate
        assertEquals("visa", mandate.brand)
        assertEquals("cb", mandate.domesticNetwork)
        assertEquals("cb", mandate.paymentProduct)
    }
}

/** A gateway error body quoting the token and the masked PAN: the SDK's error must not echo them. */
private const val ECHOING_ERROR =
    "{\"code\":4010101,\"message\":\"Invalid token tok-123\",\"description\":\"card 411111xxxxxx1111\"}"

private const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
