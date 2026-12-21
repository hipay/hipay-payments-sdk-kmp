package com.hipay.card.applepay

import com.hipay.card.recurring.RecurringBilling
import com.hipay.card.recurring.RecurringInterval
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.TrialBilling
import com.hipay.card.recurring.resolveRecurringTerms
import com.hipay.card.validation.CardNetwork
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.threeds.ThreeDSLauncher
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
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
 * The shared Apple Pay subscription flow, without PassKit: the checks before the sheet, then the step
 * run once the customer authorized, per mode. A fake HTTP server and a fake challenge launcher stand in
 * for the gateway and the 3DS page; virtual time stands in for the 20 s budget. One test per row of
 * the spec's I/O matrix.
 */
class ApplePaySubscriptionTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.hipay.demo",
        privateKeyPassword = "p12pass",
        merchantDisplayName = "MyShop",
    )
    private val today = "2026-10-20"

    // --- Fakes --------------------------------------------------------------------------------------

    /** Every API call, in order: "tokenize", "update", "order" or "read". Monitoring traffic is ignored. */
    private val calls = mutableListOf<String>()

    /** The networks query: counts its calls and answers [networks]. */
    private var availabilityCalls = 0
    private fun availability(networks: List<CardNetwork> = listOf(CardNetwork.VISA, CardNetwork.CB)) =
        { _: String -> availabilityCalls++; networks }

    /** Answers with a fixed callback (null = closed) and records the launches. */
    private class FakeLauncher(private val callbackUrl: String? = null) : ThreeDSLauncher {
        var launches = 0
        override fun launchInApp(url: String, callbackScheme: String, onResult: (String?) -> Unit) {
            launches++
            onResult(callbackUrl)
        }
    }

    /** The gateway, on the test scheduler so delays run in virtual time. */
    private fun TestScope.coordinator(
        tokenJson: String = tokenJson(),
        tokenStatus: HttpStatusCode = HttpStatusCode.OK,
        tokenDelayMs: Long = 0,
        orderJson: String = orderJson("completed", "118"),
        orderStatus: HttpStatusCode = HttpStatusCode.OK,
        orderDelayMs: Long = 0,
        orderHangs: Boolean = false,
        orderLost: Boolean = false,
        readJson: String = readJson("completed", "118"),
    ): WalletCoordinator {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("apple-pay/token.json") -> {
                            calls += "tokenize"
                            if (tokenDelayMs > 0) delay(tokenDelayMs)
                            respond(tokenJson, tokenStatus, json)
                        }
                        path.endsWith("token/update") -> {
                            calls += "update"
                            respond("{\"multi_use\":1}", HttpStatusCode.OK, json)
                        }
                        path.endsWith("/order") -> {
                            calls += "order"
                            if (orderDelayMs > 0) delay(orderDelayMs)
                            if (orderHangs) awaitCancellation()
                            if (orderLost) throw IllegalStateException("connection reset")
                            respond(orderJson, orderStatus, json)
                        }
                        path.contains("/transaction/") -> {
                            calls += "read"
                            respond(readJson, HttpStatusCode.OK, json)
                        }
                        else -> respond("", HttpStatusCode.OK)
                    }
                }
            },
        )
        return WalletCoordinator(config, engine)
    }

    private fun tokenJson(brand: String = "visa") =
        "{\"token\":\"tok-123\",\"request_id\":\"7\",\"multi_use\":1,\"brand\":\"$brand\"," +
            "\"pan\":\"411111xxxxxx1111\",\"card_expiry_month\":\"12\",\"card_expiry_year\":\"2028\"}"

    private fun orderJson(state: String, status: String, forwardUrl: String? = null) = buildString {
        append("{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"")
        if (forwardUrl != null) append(",\"forwardUrl\":\"$forwardUrl\"")
        append("}")
    }

    private fun readJson(state: String, status: String) =
        "{\"transaction\":{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"}}"

    private fun regular(amount: String = "9.99", startDate: String? = null, endDate: String? = null) =
        RecurringBilling("Abonnement Demo HiPay", amount, RecurringInterval.MONTH, 1, startDate, endDate)

    private fun terms(
        plan: RecurringPlan = RecurringPlan.SIMPLE,
        regularBilling: RecurringBilling = regular(),
        trialBilling: TrialBilling? = null,
    ) = RecurringTerms(
        plan, "Abonnement Demo HiPay", regularBilling, trialBilling,
        "https://demo.hipay.com/abonnement", "https://demo.hipay.com/notify",
    )

    private fun trialTerms(amount: String = "1.00") =
        terms(RecurringPlan.TRIAL, trialBilling = TrialBilling("Essai", amount, RecurringInterval.MONTH, 1))

    private fun deferredTerms() = terms(RecurringPlan.DEFERRED, regular(startDate = "2026-11-15"))

    private fun boundedFutureTerms() = terms(RecurringPlan.BOUNDED, regular(startDate = "2026-11-15", endDate = "2027-10-15"))

    private fun resolved(terms: RecurringTerms = terms(), currency: String = "EUR"): ResolvedRecurringTerms =
        resolveRecurringTerms(terms, currency, today)

    private fun order(amount: String = "9.99", currency: String = "EUR") = ApplePayOrder(
        orderId = "AP-1",
        amount = amount,
        currency = currency,
        countryCode = "FR",
        description = "d",
        redirectScheme = "hipaydemo",
        signature = "sig",
    )

    private fun TestScope.sale(
        coordinator: WalletCoordinator = coordinator(),
        launcher: ThreeDSLauncher = FakeLauncher(),
        terms: ResolvedRecurringTerms = resolved(),
    ) = SubscriptionAuthorization(
        coordinator, coordinator.threeDSResolver(applePayConfig, launcher), applePayConfig, order(), terms,
    )

    private fun TestScope.tokenOnly(coordinator: WalletCoordinator = coordinator(), terms: ResolvedRecurringTerms = resolved()) =
        TokenOnlyAuthorization(coordinator, applePayConfig, terms)

    private fun assertMandate(mandate: RecurringMandate, reference: String? = "800000000001") {
        assertEquals("tok-123", mandate.token)
        assertEquals("visa", mandate.brand)
        assertEquals("visa", mandate.paymentProduct)
        assertEquals("411111xxxxxx1111", mandate.pan)
        assertEquals("12", mandate.expiryMonth)
        assertEquals("2028", mandate.expiryYear)
        assertEquals(reference, mandate.transactionReference)
    }

    private fun assertValidation(message: String, e: HiPayException) {
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals(message, e.message)
    }

    // --- Before the sheet: Sale -----------------------------------------------------------------------

    private suspend fun prepareSale(
        terms: RecurringTerms = terms(),
        order: ApplePayOrder = order(),
        referenceDate: String = today,
        recurringSupported: Boolean = true,
        networks: List<CardNetwork> = listOf(CardNetwork.VISA, CardNetwork.CB),
        cfg: HiPayApplePayConfig = applePayConfig,
    ) = prepareSubscriptionSheet(cfg, order, terms, referenceDate, recurringSupported, availability(networks))

    @Test
    fun sale_sheet_showsTheOrderAmountAndTheResolvedTerms() = runTest {
        val prepared = prepareSale()

        assertEquals("9.99", prepared.sheet.amount)
        assertEquals("EUR", prepared.sheet.currencyCode)
        assertEquals("FR", prepared.sheet.countryCode)
        assertEquals(listOf(CardNetwork.VISA, CardNetwork.CB), prepared.sheet.supportedNetworks)
        assertEquals(999L, prepared.terms.total.minorUnits)
        assertEquals(1, availabilityCalls)
    }

    @Test
    fun sale_refusedBeforeTheSheet_namingTheParameter_noAvailabilityCall() = runTest {
        assertValidation(
            "Apple Pay recurring: a deferred plan is not an immediate plan; no first payment is placed",
            assertFailsWith { prepareSale(terms = deferredTerms(), order = order(amount = "0.00")) },
        )
        assertValidation(
            "Apple Pay recurring: order.amount must equal the total due today",
            assertFailsWith { prepareSale(order = order(amount = "12.00")) },
        )
        assertValidation(
            "Apple Pay recurring: currency with 3 decimals is not supported for a payment placed by the SDK",
            assertFailsWith { prepareSale(terms = terms(regularBilling = regular("12.345")), order = order("12.35", "TND")) },
        )
        assertEquals(0, availabilityCalls)
    }

    // A 3-decimal amount in a 3-decimal currency is refused on the currency, not on the amount format.
    @Test
    fun sale_threeDecimalCurrencyAndAmount_refusedOnTheCurrency() = runTest {
        assertValidation(
            "Apple Pay recurring: currency with 3 decimals is not supported for a payment placed by the SDK",
            assertFailsWith { prepareSale(terms = terms(regularBilling = regular("12.345")), order = order("12.345", "TND")) },
        )
        assertEquals(0, availabilityCalls)
    }

    @Test
    fun sale_boundedImmediate_isAccepted() = runTest {
        prepareSale(terms = terms(RecurringPlan.BOUNDED, regular(endDate = "2027-09-20")))
    }

    @Test
    fun sale_malformedDates_refusedNamingTheField_noAvailabilityCall() = runTest {
        assertValidation(
            "Apple Pay recurring: referenceDate must be a YYYY-MM-DD date",
            assertFailsWith { prepareSale(referenceDate = "20/10/2026") },
        )
        assertValidation(
            "Apple Pay recurring: regularBilling.endDate must be a YYYY-MM-DD date",
            assertFailsWith { prepareSale(terms = terms(RecurringPlan.BOUNDED, regular(endDate = "2027-9-20"))) },
        )
        assertEquals(0, availabilityCalls)
    }

    @Test
    fun sale_unavailable_refusedAsTheNominalPayment() = runTest {
        assertValidation(
            "Apple Pay: no card network is selectable for this payment",
            assertFailsWith { prepareSale(networks = emptyList()) },
        )
        assertEquals(1, availabilityCalls)
    }

    // The merchant restriction narrows the networks, as for the nominal payment.
    @Test
    fun sale_merchantRestriction_narrowsTheNetworks() = runTest {
        val restricted = HiPayApplePayConfig("merchant.x", "p12pass", "MyShop", allowedNetworks = listOf(CardNetwork.CB))
        assertEquals(listOf(CardNetwork.CB), prepareSale(cfg = restricted).sheet.supportedNetworks)
    }

    // A JPY Sale carries its ISO amount, with no decimals, to the sheet.
    @Test
    fun sale_jpy_orderInTheCurrencyDecimals_reachesTheSheet() = runTest {
        val prepared = prepareSale(terms = terms(regularBilling = regular("1200")), order = order("1200", "JPY"))
        assertEquals("1200", prepared.sheet.amount)
        assertEquals("JPY", prepared.sheet.currencyCode)
        assertEquals(1200L, prepared.terms.total.minorUnits)
    }

    @Test
    fun sale_jpy_orderWithDecimals_refusedOnTheAmount() = runTest {
        listOf("1200.00", "1200.5").forEach { amount ->
            assertValidation(
                "amount: must have exactly 0 decimals for JPY (e.g. \"10\")",
                assertFailsWith { prepareSale(terms = terms(regularBilling = regular("1200")), order = order(amount, "JPY")) },
            )
        }
        assertEquals(0, availabilityCalls)
    }

    // A 3-decimal currency is refused on the currency, whatever the amount.
    @Test
    fun sale_threeDecimalCurrency_anyAmount_refusedOnTheCurrency() = runTest {
        listOf("12", "12.3", "12.34", "12.345", "12.3456", "x").forEach { amount ->
            assertValidation(
                "Apple Pay recurring: currency with 3 decimals is not supported for a payment placed by the SDK",
                assertFailsWith { prepareSale(terms = terms(regularBilling = regular("12.345")), order = order(amount, "TND")) },
            )
        }
        assertEquals(0, availabilityCalls)
    }

    // iOS 16 first: nothing else is checked, nothing is called.
    @Test
    fun sale_ios15_requiresIos16_beforeAnyOtherCheck() = runTest {
        assertValidation(
            "Apple Pay recurring: requires iOS 16",
            assertFailsWith { prepareSale(terms = deferredTerms(), referenceDate = "x", recurringSupported = false) },
        )
        assertEquals(0, availabilityCalls)
    }

    // The order is checked before the terms, the terms before the Sale, all before availability.
    @Test
    fun sale_checkOrder_configOrderTermsSale() = runTest {
        val noName = HiPayApplePayConfig("merchant.x", "p12pass", "")
        assertValidation(
            "Apple Pay configuration: merchantDisplayName is required",
            assertFailsWith { prepareSale(cfg = noName, order = order(amount = "x"), referenceDate = "x") },
        )
        assertValidation(
            "amount: must have exactly 2 decimals for EUR (e.g. \"10.00\")",
            assertFailsWith { prepareSale(order = order(amount = "9.9"), referenceDate = "x") },
        )
        assertValidation(
            "Apple Pay: currency must be a 3-letter ISO code",
            assertFailsWith { prepareSale(order = order(currency = "EURO"), referenceDate = "x") },
        )
        assertValidation(
            "Apple Pay recurring: referenceDate must be a YYYY-MM-DD date",
            assertFailsWith { prepareSale(terms = deferredTerms(), referenceDate = "x") },
        )
        assertEquals(0, availabilityCalls)
    }

    // --- Before the sheet: token only -----------------------------------------------------------------

    private suspend fun prepareTokenOnly(
        terms: RecurringTerms = terms(),
        currency: String = "EUR",
        countryCode: String = "FR",
        referenceDate: String = today,
        recurringSupported: Boolean = true,
        networks: List<CardNetwork> = listOf(CardNetwork.VISA),
    ) = prepareTokenOnlySheet(applePayConfig, terms, referenceDate, currency, countryCode, recurringSupported, availability(networks))

    // The sheet's amount is the amount due today, in the currency's own decimals; any plan.
    @Test
    fun tokenOnly_sheetAmountIsTheAmountDue_anyPlan() = runTest {
        assertEquals("9.99", prepareTokenOnly().sheet.amount)
        assertEquals("1.00", prepareTokenOnly(trialTerms()).sheet.amount)
        assertEquals("0.00", prepareTokenOnly(trialTerms(amount = "0")).sheet.amount)
        assertEquals("0.00", prepareTokenOnly(deferredTerms()).sheet.amount)
        assertEquals("0.00", prepareTokenOnly(boundedFutureTerms()).sheet.amount)
        assertEquals("1200", prepareTokenOnly(terms(regularBilling = regular("1200")), currency = "JPY").sheet.amount)
        val tnd = prepareTokenOnly(terms(regularBilling = regular("12.345")), currency = "tnd", countryCode = "tn")
        assertEquals("12.345", tnd.sheet.amount)
        assertEquals("TND", tnd.sheet.currencyCode)
        assertEquals("TN", tnd.sheet.countryCode)
    }

    @Test
    fun tokenOnly_refusedBeforeTheSheet_noAvailabilityCall() = runTest {
        assertValidation("Apple Pay recurring: requires iOS 16", assertFailsWith { prepareTokenOnly(recurringSupported = false) })
        assertValidation("Apple Pay: country must be a 2-letter ISO code", assertFailsWith { prepareTokenOnly(countryCode = "FRA") })
        assertValidation(
            "Apple Pay recurring: referenceDate must be a valid calendar date",
            assertFailsWith { prepareTokenOnly(referenceDate = "2026-02-30") },
        )
        assertValidation(
            "Apple Pay recurring: regularBilling.startDate must be a YYYY-MM-DD date",
            assertFailsWith { prepareTokenOnly(terms(RecurringPlan.DEFERRED, regular(startDate = "15/11/2026"))) },
        )
        assertEquals(0, availabilityCalls)
        assertValidation(
            "Apple Pay: no card network is selectable for this payment",
            assertFailsWith { prepareTokenOnly(networks = emptyList()) },
        )
    }

    // --- After authorization: Sale --------------------------------------------------------------------

    @Test
    fun sale_accepted_transactionMandateAmountDueCurrency() = runTest {
        listOf("118", "117").forEach { status ->
            calls.clear()
            val verdict = sale(coordinator(orderJson = orderJson("completed", status))).authorize(PAYMENT_DATA)

            assertTrue(verdict.succeeded)
            val accepted = assertIs<ApplePaySubscriptionResult.Accepted>(verdict.outcome)
            assertEquals(status, accepted.transaction.status)
            assertMandate(accepted.mandate)
            assertEquals("9.99", accepted.amountDue)
            assertEquals("EUR", accepted.currency)
            assertEquals(listOf("tokenize", "order"), calls)
        }
    }

    @Test
    fun sale_declinedErrorPending_mappedOnTheState() = runTest {
        val declined = sale(coordinator(orderJson = orderJson("declined", "113"))).authorize(PAYMENT_DATA)
        assertFalse(declined.succeeded)
        assertEquals("113", assertIs<ApplePaySubscriptionResult.Declined>(declined.outcome).transaction.status)

        val error = sale(coordinator(orderJson = orderJson("error", "0"))).authorize(PAYMENT_DATA)
        assertFalse(error.succeeded)
        assertEquals(TransactionState.ERROR, assertIs<ApplePaySubscriptionResult.NotCompleted>(error.outcome).transaction.state)

        val pending = sale(coordinator(orderJson = orderJson("pending", "112"))).authorize(PAYMENT_DATA)
        assertFalse(pending.succeeded)
        val outcome = assertIs<ApplePaySubscriptionResult.Pending>(pending.outcome)
        assertEquals("AP-1", outcome.orderId)
        assertEquals("800000000001", outcome.transaction?.transactionReference)
        assertMandate(outcome.mandate)
        assertEquals("9.99", outcome.amountDue)
        assertEquals("EUR", outcome.currency)
    }

    @Test
    fun sale_responseLost_pendingWithOrderIdAndMandate() = runTest {
        val verdict = sale(coordinator(orderLost = true)).authorize(PAYMENT_DATA)

        val pending = assertIs<ApplePaySubscriptionResult.Pending>(verdict.outcome)
        assertEquals("AP-1", pending.orderId)
        assertNull(pending.transaction)
        assertMandate(pending.mandate, reference = null)
    }

    @Test
    fun sale_invalidToken_thatError_noOrder() = runTest {
        val e = assertFailsWith<HiPayException> {
            sale(coordinator(tokenJson = "{}", tokenStatus = HttpStatusCode.InternalServerError)).authorize(PAYMENT_DATA)
        }
        assertEquals(HiPayErrorCode.SERVER, e.code)
        assertEquals(listOf("tokenize"), calls)
    }

    @Test
    fun sale_unreadablePaymentData_client_nothingCalled() = runTest {
        listOf(null, "").forEach { data ->
            val e = assertFailsWith<HiPayException> { sale().authorize(data) }
            assertEquals(HiPayErrorCode.CLIENT, e.code)
        }
        assertTrue(calls.isEmpty())
    }

    // The 20 s budget runs out in the tokenization: an error, no mandate, no order.
    @Test
    fun sale_budgetInTokenization_network_noOrder() = runTest {
        val authorization = sale(coordinator(tokenDelayMs = 25_000))
        val e = assertFailsWith<HiPayException> { authorization.authorize(PAYMENT_DATA) }

        assertEquals(HiPayErrorCode.NETWORK, e.code)
        assertEquals(20_000, currentTime)
        assertEquals(listOf("tokenize"), calls)
        // The sheet lost afterwards has no mandate to report either.
        assertEquals(HiPayErrorCode.NETWORK, assertFailsWith<HiPayException> { authorization.interrupted() }.code)
    }

    // The budget runs out in the order: pending, with the order id and the mandate, no transaction.
    @Test
    fun sale_budgetInTheOrder_pendingWithOrderIdAndMandate() = runTest {
        val verdict = sale(coordinator(tokenDelayMs = 5_000, orderDelayMs = 25_000)).authorize(PAYMENT_DATA)

        assertFalse(verdict.succeeded)
        assertEquals(20_000, currentTime)
        val pending = assertIs<ApplePaySubscriptionResult.Pending>(verdict.outcome)
        assertEquals("AP-1", pending.orderId)
        assertNull(pending.transaction)
        assertMandate(pending.mandate, reference = null)
        assertEquals("9.99", pending.amountDue)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    // Within the budget, a slow chain still completes.
    @Test
    fun sale_justWithinTheBudget_accepted() = runTest {
        val verdict = sale(coordinator(tokenDelayMs = 9_000, orderDelayMs = 10_000)).authorize(PAYMENT_DATA)
        assertIs<ApplePaySubscriptionResult.Accepted>(verdict.outcome)
    }

    // PassKit closes the sheet while authorizing: an error before the mandate, pending after it.
    @Test
    fun sale_sheetLostWhileAuthorizing_pendingOnlyOnceTheMandateIsKnown() = runTest {
        val beforeToken = sale()
        assertEquals(HiPayErrorCode.NETWORK, assertFailsWith<HiPayException> { beforeToken.interrupted() }.code)

        val inOrder = sale(coordinator(orderHangs = true))
        val job = backgroundScope.launch { runCatching { inOrder.authorize(PAYMENT_DATA) } }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        val pending = assertIs<ApplePaySubscriptionResult.Pending>(inOrder.interrupted())
        assertEquals("AP-1", pending.orderId)
        assertNull(pending.transaction)
        assertMandate(pending.mandate, reference = null)
        job.cancel()
    }

    // The sheet lost during the tokenization was answered "no order": the token arriving later places none.
    @Test
    fun sale_sheetLostDuringTokenization_noOrderAfterwards() = runTest {
        val authorization = sale(coordinator(tokenDelayMs = 5_000))
        val job = backgroundScope.launch { runCatching { authorization.authorize(PAYMENT_DATA) } }
        testScheduler.advanceTimeBy(1_000)
        testScheduler.runCurrent()
        assertEquals(HiPayErrorCode.NETWORK, assertFailsWith<HiPayException> { authorization.interrupted() }.code)

        testScheduler.advanceTimeBy(30_000)
        testScheduler.runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(listOf("tokenize"), calls)
    }

    // Once a token was obtained, a second authorization on the same sheet is answered with a failure:
    // no second token, no second order.
    @Test
    fun sale_secondAuthorizationAfterAToken_refused() = runTest {
        val authorization = sale(coordinator(orderJson = REFUSAL, orderStatus = HttpStatusCode.BadRequest))
        assertEquals(HiPayErrorCode.API, assertFailsWith<HiPayException> { authorization.authorize(PAYMENT_DATA) }.code)

        val retry = authorization.authorize(PAYMENT_DATA)
        assertFalse(retry.succeeded)
        assertNull(retry.outcome)
        assertNull(retry.stepUp)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    // Before any token, a new attempt is a fresh one.
    @Test
    fun sale_secondAuthorizationWithoutAToken_runs() = runTest {
        val authorization = sale()
        assertFailsWith<HiPayException> { authorization.authorize(null) }
        assertIs<ApplePaySubscriptionResult.Accepted>(authorization.authorize(PAYMENT_DATA).outcome)
    }

    @Test
    fun sale_cancelled_noMandate() = runTest {
        assertSame(ApplePaySubscriptionResult.Cancelled, sale().cancelled())
        assertTrue(calls.isEmpty())
    }

    // --- After authorization: 3DS ---------------------------------------------------------------------

    private suspend fun TestScope.challenged(readJson: String, launcher: FakeLauncher = FakeLauncher()): ApplePaySubscriptionResult {
        val forwarding = orderJson("forwarding", "140", forwardUrl = "https://stage-secure.example/3ds")
        val verdict = sale(coordinator(orderJson = forwarding, readJson = readJson), launcher).authorize(PAYMENT_DATA)
        // The sheet completes as a success, the challenge waits for it to close.
        assertTrue(verdict.succeeded)
        assertNull(verdict.outcome)
        assertEquals(0, launcher.launches)
        val outcome = assertNotNull(verdict.stepUp).resolve()
        assertEquals(1, launcher.launches)
        return outcome
    }

    @Test
    fun threeDS_finalStateDecides() = runTest {
        val accepted = assertIs<ApplePaySubscriptionResult.Accepted>(challenged(readJson("completed", "118")))
        assertMandate(accepted.mandate)
        assertEquals("9.99", accepted.amountDue)

        assertIs<ApplePaySubscriptionResult.Declined>(challenged(readJson("declined", "113")))

        val pending = assertIs<ApplePaySubscriptionResult.Pending>(challenged(readJson("pending", "112")))
        assertEquals("AP-1", pending.orderId)
        assertMandate(pending.mandate)

        // Abandoned: the gateway still reports forwarding.
        assertIs<ApplePaySubscriptionResult.NotCompleted>(challenged(readJson("forwarding", "140")))
        assertIs<ApplePaySubscriptionResult.NotCompleted>(challenged(readJson("error", "0")))
        assertEquals(listOf("tokenize", "order", "read"), calls.take(3))
    }

    // A challenge whose resolution cannot finish: the order exists, so pending with the mandate.
    @Test
    fun threeDS_unresolved_pendingWithMandate() = runTest {
        val forwarding = orderJson("forwarding", "140", forwardUrl = "https://stage-secure.example/3ds")
        val verdict = sale(coordinator(orderJson = forwarding)).authorize(PAYMENT_DATA)
        val pending = assertIs<ApplePaySubscriptionResult.Pending>(assertNotNull(verdict.stepUp).unresolved())
        assertEquals("800000000001", pending.transaction?.transactionReference)
        assertMandate(pending.mandate)
    }

    // Forwarding without a page to present: as the nominal payment, not completed.
    @Test
    fun threeDS_forwardingWithoutUrl_notCompleted() = runTest {
        val verdict = sale(coordinator(orderJson = orderJson("forwarding", "140"))).authorize(PAYMENT_DATA)
        assertFalse(verdict.succeeded)
        assertIs<ApplePaySubscriptionResult.NotCompleted>(verdict.outcome)
    }

    // --- After authorization: token only --------------------------------------------------------------

    @Test
    fun tokenOnly_enrolled_mandateAmountDueCurrency_noOrder() = runTest {
        listOf(
            terms() to "9.99", trialTerms() to "1.00", deferredTerms() to "0.00", boundedFutureTerms() to "0.00",
        ).forEach { (terms, due) ->
            calls.clear()
            val verdict = tokenOnly(terms = resolved(terms)).authorize(PAYMENT_DATA)

            assertTrue(verdict.succeeded)
            val enrolled = assertIs<ApplePaySubscriptionTokenResult.Enrolled>(verdict.outcome)
            assertMandate(enrolled.mandate, reference = null)
            assertEquals(due, enrolled.amountDue)
            assertEquals("EUR", enrolled.currency)
            assertEquals(listOf("tokenize"), calls)
        }
        val jpy = tokenOnly(terms = resolved(terms(regularBilling = regular("1200")), "JPY")).authorize(PAYMENT_DATA)
        assertEquals("1200", assertIs<ApplePaySubscriptionTokenResult.Enrolled>(jpy.outcome).amountDue)
    }

    @Test
    fun tokenOnly_budgetOrSheetLost_network() = runTest {
        val authorization = tokenOnly(coordinator(tokenDelayMs = 25_000))
        assertEquals(HiPayErrorCode.NETWORK, assertFailsWith<HiPayException> { authorization.authorize(PAYMENT_DATA) }.code)
        assertEquals(20_000, currentTime)
        assertEquals(HiPayErrorCode.NETWORK, assertFailsWith<HiPayException> { authorization.interrupted() }.code)
        assertFalse(calls.contains("order"))
    }

    @Test
    fun tokenOnly_invalidToken_thatError() = runTest {
        val e = assertFailsWith<HiPayException> {
            tokenOnly(coordinator(tokenJson = "", tokenStatus = HttpStatusCode.BadRequest)).authorize(PAYMENT_DATA)
        }
        assertEquals(HiPayErrorCode.CLIENT, e.code)
    }

    @Test
    fun tokenOnly_secondAuthorizationAfterAToken_refused() = runTest {
        val authorization = tokenOnly()
        assertIs<ApplePaySubscriptionTokenResult.Enrolled>(authorization.authorize(PAYMENT_DATA).outcome)

        val retry = authorization.authorize(PAYMENT_DATA)
        assertFalse(retry.succeeded)
        assertNull(retry.outcome)
        assertEquals(listOf("tokenize"), calls)
    }

    @Test
    fun tokenOnly_cancelled() = runTest {
        assertSame(ApplePaySubscriptionTokenResult.Cancelled, tokenOnly().cancelled())
    }

    // --- Mandate --------------------------------------------------------------------------------------

    // Printing the mandate never shows the token.
    @Test
    fun mandate_toString_omitsTheToken() = runTest {
        val verdict = tokenOnly().authorize(PAYMENT_DATA)
        val text = assertIs<ApplePaySubscriptionTokenResult.Enrolled>(verdict.outcome).mandate.toString()
        assertFalse(text.contains("tok-123"))
        assertTrue(text.contains("paymentProduct=visa"))
    }

    // The schedule the sheet showed, for the backend to charge on: a one-month trial from today.
    @Test
    fun mandate_carriesTheSchedule() = runTest {
        val verdict = tokenOnly(terms = resolved(trialTerms())).authorize(PAYMENT_DATA)
        val mandate = assertIs<ApplePaySubscriptionTokenResult.Enrolled>(verdict.outcome).mandate
        assertEquals("2026-10-20", mandate.trialStartDate)
        assertEquals("2026-11-20", mandate.trialEndDate)
        assertEquals("2026-11-20", mandate.regularStartDate)
        assertTrue(mandate.toString().contains("regularStartDate=2026-11-20"))
    }
}

private const val REFUSAL = "{\"code\":4010101,\"message\":\"Refused\"}"

private const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
