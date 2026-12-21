package com.hipay.card.applepay

import com.hipay.card.model.CardToken
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.monitoring.CheckoutDataSender
import com.hipay.core.monitoring.CheckoutSession
import com.hipay.core.monitoring.HiPayInternalApi
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.http.parseUrlEncodedParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The reusable HiPay token of the recurring path: `multi_use=1` at tokenization, then the Secure Vault
 * update when the response does not confirm it. One test per row of the spec's I/O matrix.
 */
@OptIn(HiPayInternalApi::class)
class ApplePayReusableTokenTest {

    @AfterTest
    fun closeSession() = CheckoutSession.resetForTest()

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.hipay.demo",
        privateKeyPassword = "p12pass",
        merchantDisplayName = "MyShop",
    )

    /** Secure Vault calls only, in order; monitoring traffic shares the engine and is ignored. */
    private val vaultCalls = mutableListOf<HttpRequestData>()

    private fun coordinator(
        tokenJson: String = tokenJson(multiUse = 0),
        tokenStatus: HttpStatusCode = HttpStatusCode.OK,
        updateJson: String = "{\"multi_use\":1}",
        updateStatus: HttpStatusCode = HttpStatusCode.OK,
        tokenDelayMs: Long = 0,
        updateFailsInTransport: Boolean = false,
        tokenFailsInTransport: Boolean = false,
        onTokenize: () -> Unit = {},
    ): WalletCoordinator {
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("apple-pay/token.json") -> {
                    vaultCalls += request
                    if (tokenDelayMs > 0) delay(tokenDelayMs)
                    if (tokenFailsInTransport) throw IllegalStateException("connection reset")
                    onTokenize()
                    respond(tokenJson, tokenStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                path.endsWith("token/update") -> {
                    vaultCalls += request
                    if (updateFailsInTransport) throw IllegalStateException("connection reset")
                    respond(updateJson, updateStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> respond("", HttpStatusCode.OK)
            }
        }
        return WalletCoordinator(config, engine)
    }

    private fun tokenJson(multiUse: Int?, requestId: String? = "7") = buildString {
        append("{\"token\":\"tok-123\",\"brand\":\"VISA\",\"domestic_network\":\"cb\",\"country\":\"FR\",")
        append("\"pan\":\"411111xxxxxx1111\",\"card_expiry_month\":\"12\",\"card_expiry_year\":\"2030\"")
        if (requestId != null) append(",\"request_id\":\"$requestId\"")
        if (multiUse != null) append(",\"multi_use\":$multiUse")
        append("}")
    }

    /** Every field of [CardToken], each with a distinct value. */
    private fun fullTokenJson(multiUse: Int) = """
        {"token":"tok-123","request_id":"42","card_id":"card-7","multi_use":$multiUse,"brand":"VISA",
        "pan":"411111xxxxxx1111","card_holder":"Jane Doe","card_expiry_month":"12","card_expiry_year":"2030",
        "issuer":"BANK","country":"FR","domestic_network":"cb","card_type":"debit","card_category":"classic",
        "forbidden_issuer_country":false}
    """.trimIndent()

    private suspend fun HttpRequestData.form(): Parameters =
        body.toByteArray().decodeToString().parseUrlEncodedParameters()

    private fun paths() = vaultCalls.map { it.url.encodedPath }

    private suspend fun reusable(coordinator: WalletCoordinator, cfg: HiPayApplePayConfig = applePayConfig): CardToken =
        coordinator.reusableToken(PAYMENT_DATA, cfg)

    private fun assertTokenizationFields(form: Parameters, multiUse: String?) {
        assertEquals(PAYMENT_DATA, form["apple_pay_token"])
        assertEquals("p12pass", form["private_key_pass"])
        assertEquals(multiUse, form["multi_use"])
        assertEquals(setOfNotNull("apple_pay_token", "private_key_pass", multiUse?.let { "multi_use" }), form.names())
    }

    private fun assertReturnedToken(token: CardToken) {
        assertEquals("tok-123", token.token)
        assertEquals(1, token.multiUse)
        assertEquals("VISA", token.brand)
        assertEquals("cb", token.domesticNetwork)
        assertEquals("411111xxxxxx1111", token.pan)
        assertEquals("12", token.cardExpiryMonth)
        assertEquals("2030", token.cardExpiryYear)
    }

    /** Asserts the failure carries [code] and echoes neither the token nor a response body. */
    private fun assertFailure(code: HiPayErrorCode, e: HiPayException) {
        assertEquals(code, e.code)
        val text = generateSequence<Throwable>(e) { it.cause }.joinToString { it.message.orEmpty() }
        assertFalse(text.contains("tok-123"), "the error echoes the token")
        assertFalse(text.contains("411111"), "the error echoes the response body")
    }

    // --- Reusable at creation -------------------------------------------------------------------

    @Test
    fun reusableAtCreation_oneCallOnly_tokenReturned() = runTest {
        val token = reusable(coordinator(tokenJson = tokenJson(multiUse = 1)))

        assertEquals(1, vaultCalls.size)
        assertTrue(paths().single().endsWith("/rest/v2/apple-pay/token.json"))
        assertTokenizationFields(vaultCalls.single().form(), multiUse = "1")
        assertReturnedToken(token)
    }

    // --- Promoted -------------------------------------------------------------------------------

    @Test
    fun promoted_updateCalledWithTheTokenAndRequestId_tokenReturnedMultiUse() = runTest {
        val token = reusable(coordinator(tokenJson = tokenJson(multiUse = 0, requestId = "7")))

        assertEquals(2, vaultCalls.size)
        assertTrue(paths()[0].endsWith("/rest/v2/apple-pay/token.json"))
        assertTrue(paths()[1].endsWith("/rest/v2/token/update"))
        assertTokenizationFields(vaultCalls[0].form(), multiUse = "1")
        val update = vaultCalls[1].form()
        assertEquals(setOf("card_token", "request_id", "multi_use"), update.names())
        assertEquals("tok-123", update["card_token"])
        assertEquals("7", update["request_id"])
        assertEquals("1", update["multi_use"])
        assertReturnedToken(token)
    }

    @Test
    fun promoted_withoutMultiUseOrRequestId_requestIdDefaultsToZero() = runTest {
        reusable(coordinator(tokenJson = tokenJson(multiUse = null, requestId = null)))

        assertEquals(2, vaultCalls.size)
        assertEquals("0", vaultCalls[1].form()["request_id"])
    }

    // The update succeeds on HTTP OK: a body without multi_use, or none parseable, still confirms it.
    @Test
    fun promoted_updateOkWithoutMultiUse_isConfirmed() = runTest {
        assertReturnedToken(reusable(coordinator(updateJson = "{\"code\":0}")))
        vaultCalls.clear()
        assertReturnedToken(reusable(coordinator(updateJson = "")))
    }

    // Both calls go through the dedicated Apple Pay account when it is configured.
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun promoted_dedicatedAccount_authenticatesBothCalls() = runTest {
        val cfg = HiPayApplePayConfig(
            merchantIdentifier = "m", privateKeyPassword = "p12pass", merchantDisplayName = "MyShop",
            applePayUsername = "apuser",
        )
        reusable(coordinator(), cfg)

        val expected = "Basic " + Base64.encode("apuser:pass".encodeToByteArray())
        assertEquals(listOf(expected, expected), vaultCalls.map { it.headers[HttpHeaders.Authorization] })
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun promoted_mainAccount_authenticatesBothCalls() = runTest {
        reusable(coordinator())

        val expected = "Basic " + Base64.encode("user:pass".encodeToByteArray())
        assertEquals(listOf(expected, expected), vaultCalls.map { it.headers[HttpHeaders.Authorization] })
    }

    // The token comes from the tokenization: an update answering other values must not replace it.
    @Test
    fun promoted_updateAnsweringOtherValues_tokenStillFromTheTokenization() = runTest {
        val update = "{\"token\":\"tok-999\",\"brand\":\"MASTERCARD\",\"pan\":\"555555xxxxxx4444\"," +
            "\"card_expiry_month\":\"01\",\"card_expiry_year\":\"2031\",\"multi_use\":1}"
        assertReturnedToken(reusable(coordinator(updateJson = update)))
    }

    // Promotion keeps every field of the tokenization; only multiUse changes.
    @Test
    fun reusableToken_keepsEveryTokenizationField() = runTest {
        listOf(0 to 2, 1 to 1).forEach { (multiUse, calls) ->
            vaultCalls.clear()
            val token = reusable(coordinator(tokenJson = fullTokenJson(multiUse)))
            assertEquals(calls, vaultCalls.size)
            assertEquals("tok-123", token.token)
            assertEquals("42", token.requestId)
            assertEquals("card-7", token.cardId)
            assertEquals(1, token.multiUse)
            assertEquals("VISA", token.brand)
            assertEquals("411111xxxxxx1111", token.pan)
            assertEquals("Jane Doe", token.cardHolder)
            assertEquals("12", token.cardExpiryMonth)
            assertEquals("2030", token.cardExpiryYear)
            assertEquals("BANK", token.issuer)
            assertEquals("FR", token.country)
            assertEquals("cb", token.domesticNetwork)
            assertEquals("debit", token.cardType)
            assertEquals("classic", token.cardCategory)
            assertEquals(false, token.forbiddenIssuerCountry)
        }
    }

    // Both calls go to the Secure Vault host, never to another HiPay host with the same path.
    @Test
    fun bothCallsGoToTheSecureVault() = runTest {
        reusable(coordinator())

        val vault = Environment.STAGE.secureVaultV2Url
        assertEquals(listOf(vault + "apple-pay/token.json", vault + "token/update"), vaultCalls.map { it.url.toString() })
    }

    // --- Telemetry --------------------------------------------------------------------------------

    // The recurring path reports its tokenization exactly once, as the nominal one; the update and the
    // failures report nothing.
    @Test
    fun telemetry_oneTokenizeEvent_likeTheNominalPath() = runTest {
        val nominal = tokenizeEvents(tokenJson(multiUse = 0)) { it.tokenize(PAYMENT_DATA, "p12pass") }.single()
        assertEquals("tokenize", nominal["event"])
        assertEquals("visa", nominal["payment_method"])
        assertEquals("FR", nominal["card_country"])

        val atCreation = tokenizeEvents(tokenJson(multiUse = 1)) { it.tokenizeReusable(PAYMENT_DATA, "p12pass") }
        assertEquals(listOf(nominal), atCreation)
        val promoted = tokenizeEvents(tokenJson(multiUse = 0)) { it.tokenizeReusable(PAYMENT_DATA, "p12pass") }
        assertEquals(listOf(nominal), promoted)
        val updateFails = tokenizeEvents(tokenJson(multiUse = 0), updateStatus = HttpStatusCode.InternalServerError) {
            assertFailsWith<HiPayException> { it.tokenizeReusable(PAYMENT_DATA, "p12pass") }
        }
        assertEquals(listOf(nominal), updateFails)
        val tokenizationFails = tokenizeEvents("", tokenStatus = HttpStatusCode.InternalServerError) {
            assertFailsWith<HiPayException> { it.tokenizeReusable(PAYMENT_DATA, "p12pass") }
        }
        assertEquals(emptyList(), tokenizationFails)
    }

    /**
     * Runs [call] against a tokenizer whose telemetry lands in the same engine, waits for every send,
     * and returns each event's `event`, `payment_method` and `card_country`.
     */
    private suspend fun tokenizeEvents(
        tokenJson: String,
        tokenStatus: HttpStatusCode = HttpStatusCode.OK,
        updateStatus: HttpStatusCode = HttpStatusCode.OK,
        call: suspend (ApplePayTokenizer) -> Unit,
    ): List<Map<String, String?>> {
        val bodies = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            when {
                request.url.host.endsWith("data.hipay.com") -> {
                    bodies += request.body.toByteArray().decodeToString()
                    respond("", HttpStatusCode.OK)
                }
                path.endsWith("apple-pay/token.json") ->
                    respond(tokenJson, tokenStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                path.endsWith("token/update") ->
                    respond("{\"multi_use\":1}", updateStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> error("unexpected request: ${request.url}")
            }
        }
        val sends = SupervisorJob()
        val sender = CheckoutDataSender(Environment.STAGE, engine, CoroutineScope(sends + Dispatchers.Default))
        call(ApplePayTokenizer(config, engine, sender))
        sends.children.toList().joinAll()
        return bodies.map { body ->
            val json = Json.parseToJsonElement(body).jsonObject
            listOf("event", "payment_method", "card_country").associateWith { json[it]?.jsonPrimitive?.content }
        }
    }

    // --- Tokenization fails ---------------------------------------------------------------------

    @Test
    fun tokenizationNetworkError_noUpdate() = runTest {
        val e = assertFailsWith<HiPayException> { reusable(coordinator(tokenFailsInTransport = true)) }
        assertFailure(HiPayErrorCode.NETWORK, e)
        assertEquals(1, vaultCalls.size)
    }

    @Test
    fun tokenizationGatewayError_noUpdate_existingCodes() = runTest {
        mapOf(
            HttpStatusCode.BadRequest to HiPayErrorCode.CLIENT,
            HttpStatusCode.InternalServerError to HiPayErrorCode.SERVER,
        ).forEach { (status, code) ->
            vaultCalls.clear()
            val e = assertFailsWith<HiPayException> { reusable(coordinator(tokenJson = "", tokenStatus = status)) }
            assertFailure(code, e)
            assertEquals(1, vaultCalls.size)
        }
        vaultCalls.clear()
        val api = assertFailsWith<HiPayException> {
            reusable(coordinator(tokenJson = "{\"code\":1010101,\"message\":\"Invalid\"}", tokenStatus = HttpStatusCode.BadRequest))
        }
        assertFailure(HiPayErrorCode.API, api)
        assertEquals(1, vaultCalls.size)
    }

    @Test
    fun tokenizationUnusableResponse_noUpdate_server() = runTest {
        val e = assertFailsWith<HiPayException> { reusable(coordinator(tokenJson = "not json")) }
        assertFailure(HiPayErrorCode.SERVER, e)
        assertEquals(1, vaultCalls.size)
    }

    // --- Update fails ---------------------------------------------------------------------------

    @Test
    fun updateHttpError_tokenNotReturned_updateCode() = runTest {
        mapOf(
            HttpStatusCode.BadRequest to HiPayErrorCode.CLIENT,
            HttpStatusCode.InternalServerError to HiPayErrorCode.SERVER,
        ).forEach { (status, code) ->
            vaultCalls.clear()
            val e = assertFailsWith<HiPayException> { reusable(coordinator(updateJson = "", updateStatus = status)) }
            assertFailure(code, e)
            assertEquals(2, vaultCalls.size)
        }
    }

    @Test
    fun updateNetworkError_tokenNotReturned_network() = runTest {
        val e = assertFailsWith<HiPayException> { reusable(coordinator(updateFailsInTransport = true)) }
        assertFailure(HiPayErrorCode.NETWORK, e)
        assertEquals(2, vaultCalls.size)
    }

    // --- Update not confirming ------------------------------------------------------------------

    @Test
    fun updateNotConfirming_tokenNotReturned_server() = runTest {
        val e = assertFailsWith<HiPayException> {
            reusable(coordinator(updateJson = "{\"token\":\"tok-123\",\"pan\":\"411111xxxxxx1111\",\"multi_use\":0}"))
        }
        assertFailure(HiPayErrorCode.SERVER, e)
        assertEquals(2, vaultCalls.size)
    }

    // A multi_use that is present but not the integer 1 does not confirm the update.
    @Test
    fun updateMultiUseNotTheIntegerOne_tokenNotReturned_server() = runTest {
        listOf("false", "null", "\"no\"", "true", "\"1\"").forEach { value ->
            vaultCalls.clear()
            val e = assertFailsWith<HiPayException>("multi_use=$value") {
                reusable(coordinator(updateJson = "{\"multi_use\":$value}"))
            }
            assertFailure(HiPayErrorCode.SERVER, e)
            assertEquals(2, vaultCalls.size)
        }
    }

    // --- Nominal payment ------------------------------------------------------------------------

    @Test
    fun nominalTokenization_oneCall_noMultiUseField() = runTest {
        val token = ApplePayTokenizer(config, MockEngine { request ->
            if (request.url.encodedPath.endsWith("apple-pay/token.json")) vaultCalls += request
            respond(tokenJson(multiUse = 0), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }).tokenize(PAYMENT_DATA, "p12pass")

        assertEquals(1, vaultCalls.size)
        assertTokenizationFields(vaultCalls.single().form(), multiUse = null)
        assertEquals(0, token.multiUse)
    }

    // --- Deadline -------------------------------------------------------------------------------

    @Test
    fun deadline_cancellationStopsTheChain_noUpdate() = runTest {
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(1_000) { reusable(coordinator(tokenDelayMs = 2_000)) }
        }
        assertTrue(paths().none { it.endsWith("token/update") }, "update called after cancellation")
    }

    // Cancelled while the tokenization answers multi_use=0: the update is never requested.
    @Test
    fun deadline_cancelledWhileTokenizationAnswers_updateNeverRequested() = runTest {
        lateinit var job: Job
        val coordinator = coordinator(tokenJson = tokenJson(multiUse = 0), onTokenize = { job.cancel() })
        job = launch { reusable(coordinator) }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(1, vaultCalls.size)
        assertTrue(paths().none { it.endsWith("token/update") }, "update called after cancellation")
    }
}

private const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
