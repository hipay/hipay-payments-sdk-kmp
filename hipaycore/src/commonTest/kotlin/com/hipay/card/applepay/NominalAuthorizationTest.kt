package com.hipay.card.applepay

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
import kotlinx.coroutines.delay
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
 * The nominal Apple Pay payment once the customer authorized, without PassKit: how the sheet completes
 * and what the payment reports, for each gateway answer, a step-up and the 20 s budget.
 */
class NominalAuthorizationTest {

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

    /** Every API call, in order: "tokenize", "order" or "read". */
    private val calls = mutableListOf<String>()

    private class FakeLauncher(private val callbackUrl: String? = null) : ThreeDSLauncher {
        var launches = 0
        var scheme: String? = null
        override fun launchInApp(url: String, callbackScheme: String, onResult: (String?) -> Unit) {
            launches++
            scheme = callbackScheme
            onResult(callbackUrl)
        }
    }

    private fun TestScope.authorization(
        orderJson: String = orderJson("completed", "118"),
        orderDelayMs: Long = 0,
        readJson: String = "{\"transaction\":{\"state\":\"completed\",\"status\":\"118\",\"transactionReference\":\"800000000001\"}}",
        launcher: ThreeDSLauncher = FakeLauncher(),
    ): NominalAuthorization {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine(
            MockEngineConfig().apply {
                dispatcher = StandardTestDispatcher(testScheduler)
                addHandler { request ->
                    val path = request.url.encodedPath
                    when {
                        path.endsWith("apple-pay/token.json") -> {
                            calls += "tokenize"
                            respond("{\"token\":\"tok-123\",\"brand\":\"visa\"}", HttpStatusCode.OK, json)
                        }
                        path.endsWith("/order") -> {
                            calls += "order"
                            if (orderDelayMs > 0) delay(orderDelayMs)
                            respond(orderJson, HttpStatusCode.OK, json)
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
        val coordinator = WalletCoordinator(config, engine)
        return NominalAuthorization(coordinator, coordinator.threeDSResolver(applePayConfig, launcher), applePayConfig, order)
    }

    private fun orderJson(state: String, status: String, forwardUrl: String? = null) = buildString {
        append("{\"state\":\"$state\",\"status\":\"$status\",\"transactionReference\":\"800000000001\"")
        if (forwardUrl != null) append(",\"forwardUrl\":\"$forwardUrl\"")
        append("}")
    }

    @Test
    fun completed_sheetSucceeds_completed() = runTest {
        val verdict = authorization().authorize(PAYMENT_DATA)

        assertTrue(verdict.succeeded)
        assertNull(verdict.stepUp)
        assertEquals("800000000001", assertIs<ApplePayPaymentResult.Completed>(verdict.outcome).transaction.transactionReference)
        assertEquals(listOf("tokenize", "order"), calls)
    }

    @Test
    fun declinedPendingError_sheetFails_resultNotException() = runTest {
        val declined = authorization(orderJson("declined", "113")).authorize(PAYMENT_DATA)
        assertFalse(declined.succeeded)
        assertIs<ApplePayPaymentResult.Declined>(declined.outcome)

        val pending = authorization(orderJson("pending", "112")).authorize(PAYMENT_DATA)
        assertFalse(pending.succeeded)
        assertEquals("AP-1", assertIs<ApplePayPaymentResult.Pending>(pending.outcome).orderId)

        val error = authorization(orderJson("error", "0")).authorize(PAYMENT_DATA)
        assertFalse(error.succeeded)
        assertIs<ApplePayPaymentResult.NotCompleted>(error.outcome)
    }

    // A step-up completes the sheet as a success; the challenge runs after it, and the re-read state decides.
    @Test
    fun stepUp_sheetSucceeds_thenTheChallengeDecides() = runTest {
        val launcher = FakeLauncher()
        val forwarding = orderJson("forwarding", "140", forwardUrl = "https://stage-secure.example/3ds")
        val verdict = authorization(forwarding, launcher = launcher).authorize(PAYMENT_DATA)

        assertTrue(verdict.succeeded)
        assertNull(verdict.outcome)
        assertEquals(0, launcher.launches)
        val stepUp = assertNotNull(verdict.stepUp)
        assertIs<ApplePayPaymentResult.Completed>(stepUp.resolve())
        assertEquals(1, launcher.launches)
        assertEquals("hipaydemo", launcher.scheme)
        assertEquals(listOf("tokenize", "order", "read"), calls)

        val unresolved = assertIs<ApplePayPaymentResult.Pending>(stepUp.unresolved())
        assertEquals("AP-1", unresolved.orderId)
        assertEquals("800000000001", unresolved.transaction.transactionReference)
    }

    @Test
    fun stepUp_abandoned_notCompleted() = runTest {
        val forwarding = orderJson("forwarding", "140", forwardUrl = "https://stage-secure.example/3ds")
        val abandoned = "{\"transaction\":{\"state\":\"forwarding\",\"transactionReference\":\"800000000001\"}}"
        val verdict = authorization(forwarding, readJson = abandoned).authorize(PAYMENT_DATA)

        assertIs<ApplePayPaymentResult.NotCompleted>(assertNotNull(verdict.stepUp).resolve())
    }

    // Past the 20 s budget the order may exist: pending with the order id, the sheet completed as a failure.
    @Test
    fun budget_pendingWithTheOrderId() = runTest {
        val verdict = authorization(orderDelayMs = 25_000).authorize(PAYMENT_DATA)

        assertFalse(verdict.succeeded)
        assertEquals(20_000, currentTime)
        val pending = assertIs<ApplePayPaymentResult.Pending>(verdict.outcome)
        assertEquals("AP-1", pending.orderId)
        assertEquals(TransactionState.PENDING, pending.transaction.state)
        assertNull(pending.transaction.transactionReference)
    }

    @Test
    fun sheetLostOrCancelled() = runTest {
        val authorization = authorization()
        assertEquals("AP-1", assertIs<ApplePayPaymentResult.Pending>(authorization.interrupted()).orderId)
        assertSame(ApplePayPaymentResult.Cancelled, authorization.cancelled())
    }

    @Test
    fun unreadablePaymentData_client_nothingCalled() = runTest {
        listOf(null, "").forEach { data ->
            val e = assertFailsWith<HiPayException> { authorization().authorize(data) }
            assertEquals(HiPayErrorCode.CLIENT, e.code)
            assertEquals("Apple Pay returned an unreadable payment token", e.message)
        }
        assertTrue(calls.isEmpty())
    }
}

private const val PAYMENT_DATA = "{\"data\":\"opaque\",\"version\":\"EC_v1\"}"
