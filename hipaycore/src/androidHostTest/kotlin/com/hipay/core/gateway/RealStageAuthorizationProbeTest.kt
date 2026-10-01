package com.hipay.core.gateway

import com.hipay.card.CardTokenizer
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test

/**
 * Measures what the gateway reports for an authorization-only order, then after a capture, and whether
 * the order signature authenticates the read. Opt-in: `-Phipay.stage.probe=true`. Writes its findings
 * to `hipaycore/build/stage-probe/authorization.txt`; asserts nothing, the reading is the deliverable.
 * Credentials come from the git-ignored `.hipay_stage_env` and are never printed.
 */
class RealStageAuthorizationProbeTest {

    private val lines = mutableListOf<String>()

    private fun note(line: String) {
        lines += line
        println("[authorization-probe] $line")
    }

    @Test
    fun authorizationThenCaptureStatuses() {
        if (System.getProperty(PROBE_FLAG) != "true") return
        val env = loadStageEnv() ?: return
        val username = env["HIPAY_STAGE_USERNAME"] ?: return
        val password = env["HIPAY_STAGE_PASSWORD"] ?: return
        val passphrase = env["HIPAY_STAGE_PASSPHRASE"] ?: return
        val config = HiPayConfig(username, password, Environment.STAGE)

        val orderId = "TEST-KMP-AUTH-${System.currentTimeMillis()}"
        val amount = "1.00"
        val currency = "EUR"
        val signature = sha1Hex(orderId + amount + currency + passphrase)

        runBlocking {
            val token = CardTokenizer(config).generateToken(
                cardNumber = "4111111111111111",
                expiryMonth = "12",
                expiryYear = "2030",
                holder = "Test",
                cvc = "123",
                multiUse = false,
            )
            val base = "hipaydemo://hipay-payments/gateway/orders/$orderId"
            val tx = GatewayClient(config).requestNewOrder(
                OrderRequest(
                    orderId = orderId,
                    paymentProduct = "visa",
                    amount = amount,
                    currency = currency,
                    description = "KMP SDK authorization probe",
                    language = "fr_FR",
                    acceptUrl = "$base/accept",
                    declineUrl = "$base/decline",
                    pendingUrl = "$base/pending",
                    exceptionUrl = "$base/exception",
                    cancelUrl = "$base/cancel",
                    cardToken = token.token,
                    authenticationIndicator = 0,
                    operation = Operation.AUTHORIZATION,
                ),
                signature = signature,
            )
            note("order: state=${tx.stateRaw} status=${tx.status} authorized=${tx.authorizedAmount} captured=${tx.capturedAmount}")
            val reference = tx.transactionReference ?: run { note("order: no reference, stop"); return@runBlocking }

            read("read by reference, signed") { GatewayClient(config).getTransaction(reference, signature) }
            read("read by orderId, signed") { GatewayClient(config).getTransactionByOrderId(orderId, signature) }
            read("read by reference, unsigned") { GatewayClient(config).getTransaction(reference, null) }

            // Maintenance needs PRIVATE credentials; the SDK's public ones answer 401 "Insufficient Privilege".
            val privateUser = env["HIPAY_STAGE_PRIVATE_USERNAME"]
            val privatePassword = env["HIPAY_STAGE_PRIVATE_PASSWORD"]
            if (privateUser == null || privatePassword == null) {
                note("capture: skipped, no HIPAY_STAGE_PRIVATE_USERNAME/PASSWORD")
                return@runBlocking
            }
            val auth = "Basic " + Base64.getEncoder().encodeToString("$privateUser:$privatePassword".toByteArray())
            val (code, body) = capture(config, auth, reference)
            note("capture: http=$code status=${Regex("\"status\"\\s*:\\s*\"?(\\d+)").find(body)?.groupValues?.get(1)} message=${Regex("\"message\"\\s*:\\s*\"([^\"]*)").find(body)?.groupValues?.get(1)}")

            repeat(6) { attempt ->
                delay(5_000)
                read("read after capture +${(attempt + 1) * 5}s") { GatewayClient(config).getTransaction(reference, signature) }
            }
        }
        File("build/stage-probe").apply { mkdirs() }.resolve("authorization.txt").writeText(lines.joinToString("\n") + "\n")
    }

    private suspend fun read(label: String, block: suspend () -> com.hipay.core.gateway.model.Transaction) {
        try {
            val t = block()
            note("$label: state=${t.stateRaw} status=${t.status} authorized=${t.authorizedAmount} captured=${t.capturedAmount}")
        } catch (e: HiPayException) {
            note("$label: error code=${e.code} http=${e.httpStatus}")
        }
    }

    // Merchant-backend role: the capture the integrator's server would send.
    private fun capture(config: HiPayConfig, auth: String, reference: String): Pair<Int, String> {
        val url = URI("${config.environment.gatewayV1Url}maintenance/transaction/$reference").toURL()
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.setRequestProperty("Authorization", auth)
        conn.outputStream.use { it.write("operation=${URLEncoder.encode("capture", "UTF-8")}".toByteArray()) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        return code to body
    }

    private fun sha1Hex(input: String): String =
        MessageDigest.getInstance("SHA-1").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun loadStageEnv(): Map<String, String>? {
        var dir: File? = File(System.getProperty("user.dir"))
        repeat(4) {
            val candidate = File(dir, ".hipay_stage_env")
            if (candidate.isFile) {
                return candidate.readLines().mapNotNull { line ->
                    Regex("""export\s+(\w+)=(.*)""").find(line.trim())
                        ?.let { it.groupValues[1] to it.groupValues[2].trim('"', '\'') }
                }.toMap()
            }
            dir = dir?.parentFile ?: return null
        }
        return null
    }

    private companion object {
        const val PROBE_FLAG = "hipay.stage.probe"
    }
}
