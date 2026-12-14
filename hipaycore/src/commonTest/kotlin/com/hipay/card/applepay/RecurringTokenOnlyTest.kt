package com.hipay.card.applepay

import com.hipay.card.recurring.HiPayDate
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
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The token-only enrolment: the reusable token and its mandate, and never an order, whatever the plan.
 * The step takes no plan, amount or order: every plan (immediate, future start, deferred, free or
 * paid trial) goes through the same calls. One test per row of the spec's I/O matrix.
 */
class RecurringTokenOnlyTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.hipay.demo",
        privateKeyPassword = "p12pass",
        merchantDisplayName = "MyShop",
    )

    /** Every request the engine received, monitoring included, in order. */
    private val requests = mutableListOf<HttpRequestData>()

    private fun coordinator(
        tokenJson: String = tokenJson(),
        tokenStatus: HttpStatusCode = HttpStatusCode.OK,
        updateJson: String = "{\"multi_use\":1}",
        updateStatus: HttpStatusCode = HttpStatusCode.OK,
    ): WalletCoordinator {
        val engine = MockEngine { request ->
            requests += request
            val path = request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, "application/json")
            when {
                path.endsWith("apple-pay/token.json") -> respond(tokenJson, tokenStatus, json)
                path.endsWith("token/update") -> respond(updateJson, updateStatus, json)
                else -> respond("", HttpStatusCode.OK)
            }
        }
        return WalletCoordinator(config, engine)
    }

    private fun tokenJson(multiUse: Int = 0, brand: String = "visa", domesticNetwork: String? = null) = buildString {
        append("{\"token\":\"tok-123\",\"request_id\":\"7\",\"multi_use\":$multiUse,\"brand\":\"$brand\",")
        if (domesticNetwork != null) append("\"domestic_network\":\"$domesticNetwork\",")
        append("\"pan\":\"411111xxxxxx1111\",\"card_expiry_month\":\"12\",\"card_expiry_year\":\"2028\"}")
    }

    /** A free one-month trial resolved on 2026-10-20, unless a test passes other terms. */
    private fun terms(
        plan: RecurringPlan = RecurringPlan.TRIAL,
        startDate: HiPayDate? = null,
        trialBilling: TrialBilling? = TrialBilling("Abonnement Demo HiPay (trial)", "0", RecurringInterval.MONTH, 1),
    ): ResolvedRecurringTerms = resolveRecurringTerms(
        RecurringTerms(
            plan,
            "Abonnement Demo HiPay",
            RecurringBilling("Abonnement Demo HiPay", "9.99", RecurringInterval.MONTH, 1, startDate, null),
            trialBilling,
            "https://demo.hipay.com/abonnement",
            "https://demo.hipay.com/notify",
            null,
        ),
        "EUR",
        HiPayDate(2026, 10, 20),
    )

    private suspend fun tokenOnly(
        coordinator: WalletCoordinator,
        cfg: HiPayApplePayConfig = applePayConfig,
        terms: ResolvedRecurringTerms = terms(),
    ) = coordinator.recurringMandate(PAYMENT_DATA, cfg, terms)

    /** The HiPay API calls made, by path; analytics traffic is not an API call. */
    private fun apiCalls() = requests
        .filterNot { it.url.host.endsWith("data.hipay.com") }
        .map { it.url.toString() }

    private val vault = Environment.STAGE.secureVaultV2Url

    private fun assertMandate(mandate: RecurringMandate) {
        assertEquals("tok-123", mandate.token)
        assertEquals("visa", mandate.brand)
        assertNull(mandate.domesticNetwork)
        assertEquals("visa", mandate.paymentProduct)
        assertEquals("411111xxxxxx1111", mandate.pan)
        assertEquals("12", mandate.expiryMonth)
        assertEquals("2028", mandate.expiryYear)
        assertNull(mandate.transactionReference)
    }

    /** The error carries [code] and echoes neither the token nor a response body. */
    private fun assertFailure(code: HiPayErrorCode, e: HiPayException) {
        assertEquals(code, e.code)
        val text = generateSequence<Throwable>(e) { it.cause }.joinToString { it.message.orEmpty() }
        assertFalse(text.contains("tok-123"), "the error echoes the token")
        assertFalse(text.contains("411111"), "the error echoes a response body")
    }

    // --- Mandate only (trial, deferred, bounded starting later) --------------------------------

    @Test
    fun mandateOnly_mandateReturned_noOrderCall() = runTest {
        val mandate = tokenOnly(coordinator())

        assertMandate(mandate)
        assertEquals(listOf(vault + "apple-pay/token.json", vault + "token/update"), apiCalls())
    }

    // The schedule the backend charges on: the trial window and the regular start, the same day.
    @Test
    fun trial_mandateCarriesTheTrialAndTheRegularStart() = runTest {
        val mandate = tokenOnly(coordinator())

        assertEquals("2026-10-20", mandate.trialStartDate)
        assertEquals("2026-11-20", mandate.trialEndDate)
        assertEquals("2026-11-20", mandate.regularStartDate)
    }

    @Test
    fun deferred_mandateCarriesTheMerchantStart_noTrial() = runTest {
        val mandate = tokenOnly(
            coordinator(),
            terms = terms(RecurringPlan.DEFERRED, startDate = HiPayDate(2026, 11, 15), trialBilling = null),
        )

        assertEquals("2026-11-15", mandate.regularStartDate)
        assertNull(mandate.trialStartDate)
        assertNull(mandate.trialEndDate)
    }

    // --- Paid trial ------------------------------------------------------------------------------

    // The trial amount is the backend's to charge: the SDK places nothing for it.
    @Test
    fun paidTrial_mandateReturned_noOrderCall() = runTest {
        assertMandate(tokenOnly(coordinator()))
        assertFalse(apiCalls().any { it.endsWith("/order") }, "an order was placed")
    }

    // --- Immediate plan, token only --------------------------------------------------------------

    @Test
    fun immediatePlanTokenOnly_mandateReturned_noOrderCall() = runTest {
        val mandate = tokenOnly(coordinator(), terms = terms(RecurringPlan.SIMPLE, trialBilling = null))
        assertMandate(mandate)
        assertEquals("2026-10-20", mandate.regularStartDate)
        assertEquals(listOf(vault + "apple-pay/token.json", vault + "token/update"), apiCalls())
    }

    // --- Same account ----------------------------------------------------------------------------

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun dedicatedAccount_authenticatesEveryCall() = runTest {
        val cfg = HiPayApplePayConfig(
            merchantIdentifier = "m", privateKeyPassword = "p12pass", merchantDisplayName = "MyShop",
            applePayUsername = "apuser",
        )
        tokenOnly(coordinator(), cfg)

        val expected = "Basic " + Base64.encode("apuser:pass".encodeToByteArray())
        val apiRequests = requests.filterNot { it.url.host.endsWith("data.hipay.com") }
        assertEquals(listOf(expected, expected), apiRequests.map { it.headers[HttpHeaders.Authorization] })
    }

    // --- Co-badged card ----------------------------------------------------------------------------

    // The backend's first payment and its MITs go on the domestic network the token resolved.
    @Test
    fun coBadged_mandateKeepsTheBrandAndPaysOnTheDomesticNetwork() = runTest {
        val mandate = tokenOnly(coordinator(tokenJson = tokenJson(brand = "visa", domesticNetwork = "cb")))

        assertEquals("visa", mandate.brand)
        assertEquals("cb", mandate.domesticNetwork)
        assertEquals("cb", mandate.paymentProduct)
    }

    // --- Already reusable ------------------------------------------------------------------------

    @Test
    fun alreadyReusable_oneCallOnly_mandateReturned() = runTest {
        assertMandate(tokenOnly(coordinator(tokenJson = tokenJson(multiUse = 1))))
        assertEquals(listOf(vault + "apple-pay/token.json"), apiCalls())
    }

    // --- Token fails -------------------------------------------------------------------------------

    @Test
    fun tokenizationFails_thatError_noFurtherCall() = runTest {
        listOf(
            HttpStatusCode.BadRequest to HiPayErrorCode.API,
            HttpStatusCode.InternalServerError to HiPayErrorCode.SERVER,
        ).forEach { (status, code) ->
            requests.clear()
            val e = assertFailsWith<HiPayException> {
                tokenOnly(coordinator(tokenJson = ECHOING_ERROR, tokenStatus = status))
            }
            assertFailure(code, e)
            assertEquals(listOf(vault + "apple-pay/token.json"), apiCalls())
        }
    }

    @Test
    fun updateFails_thatError_noFurtherCall() = runTest {
        val e = assertFailsWith<HiPayException> {
            tokenOnly(coordinator(updateJson = ECHOING_ERROR, updateStatus = HttpStatusCode.InternalServerError))
        }
        assertFailure(HiPayErrorCode.SERVER, e)
        assertEquals(listOf(vault + "apple-pay/token.json", vault + "token/update"), apiCalls())
    }

    @Test
    fun updateNotConfirming_thatError_noFurtherCall() = runTest {
        val e = assertFailsWith<HiPayException> {
            tokenOnly(coordinator(updateJson = "{\"token\":\"tok-123\",\"pan\":\"411111xxxxxx1111\",\"multi_use\":0}"))
        }
        assertFailure(HiPayErrorCode.SERVER, e)
        assertEquals(listOf(vault + "apple-pay/token.json", vault + "token/update"), apiCalls())
    }
}

/** A gateway error body quoting the token and the masked PAN: the SDK's error must not echo them. */
private const val ECHOING_ERROR =
    "{\"code\":4010101,\"message\":\"Invalid token tok-123\",\"description\":\"card 411111xxxxxx1111\"}"

private const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
