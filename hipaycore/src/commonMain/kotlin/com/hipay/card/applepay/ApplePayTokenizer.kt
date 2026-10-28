// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
package com.hipay.card.applepay

import com.hipay.card.model.CardToken
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.http.HipayHttpClient
import com.hipay.core.http.defaultHttpClientEngine
import com.hipay.core.monitoring.CheckoutData
import com.hipay.core.monitoring.CheckoutDataSender
import com.hipay.core.monitoring.CheckoutEvent
import com.hipay.core.monitoring.CheckoutSession
import com.hipay.core.monitoring.Monitoring
import com.hipay.core.monitoring.utcTimestamp
import io.ktor.client.engine.HttpClientEngine
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Secure Vault wallet tokenization (Apple Pay). Exchanges the opaque `PKPayment` token payload for a
 * HiPay card token via `POST {secure-vault-v2}apple-pay/token.json`, mirroring the web hosted-fields
 * flow (`apple-pay-api.js`) and the legacy iOS client. Lives on the `com.hipay.card` PCI path — the
 * `paymentData` and the resulting token are NEVER logged.
 */
public class ApplePayTokenizer internal constructor(
    private val config: HiPayConfig,
    engine: HttpClientEngine,
    private val monitoring: CheckoutDataSender = CheckoutDataSender(config.environment, engine),
) {
    public constructor(config: HiPayConfig) : this(config, defaultHttpClientEngine())

    private val http = HipayHttpClient(config, engine)

    /**
     * Tokenizes the Apple Pay [paymentData] (the JSON string of `PKPayment.token.paymentData`).
     * [privateKeyPassword] is the merchant `.p12` password sent as `private_key_pass`. Returns the
     * HiPay [CardToken] (its brand / domestic network drives the order's `payment_product`).
     */
    @Throws(HiPayException::class, CancellationException::class)
    public suspend fun tokenize(paymentData: String, privateKeyPassword: String): CardToken =
        tokenize(paymentData, privateKeyPassword, multiUse = false)

    /**
     * Tokenizes for a subscription: asks for `multi_use=1` and, when the response does not confirm
     * it, promotes the token with `POST {secure-vault-v2}token/update`, as web hosted fields do. The
     * returned token is the tokenization's (brand, pan, expiry) with `multiUse = 1`; any failure
     * discards it.
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun tokenizeReusable(paymentData: String, privateKeyPassword: String): CardToken {
        val token = tokenize(paymentData, privateKeyPassword, multiUse = true)
        if (token.multiUse == 1) return token
        val body = http.postForm(
            url = config.environment.secureVaultV2Url + "token/update",
            fields = linkedMapOf(
                "card_token" to token.token,
                "request_id" to (token.requestId ?: "0"),
                "multi_use" to "1",
            ),
        )
        // HTTP OK confirms the update; a JSON body carrying `multi_use` must still say 1.
        val response = try {
            walletJson.parseToJsonElement(body) as? JsonObject
        } catch (e: Exception) {
            null
        }
        val multiUse = response?.get("multi_use")
        if (multiUse != null && (multiUse as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull != 1) {
            throw HiPayException(
                code = HiPayErrorCode.SERVER,
                message = "Secure Vault did not make the token reusable (token/update)",
            )
        }
        return token.reusable()
    }

    private suspend fun tokenize(paymentData: String, privateKeyPassword: String, multiUse: Boolean): CardToken {
        val fields = linkedMapOf(
            "apple_pay_token" to paymentData,
            "private_key_pass" to privateKeyPassword,
        )
        if (multiUse) fields["multi_use"] = "1"
        val body = http.postForm(
            url = config.environment.secureVaultV2Url + "apple-pay/token.json",
            fields = fields,
        )
        val token = try {
            walletJson.decodeFromString(CardToken.serializer(), body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The body may echo request context — never attach it (or the parsing exception) to the
            // error (PCI).
            throw HiPayException(
                code = HiPayErrorCode.SERVER,
                message = "Unusable Secure Vault response (apple-pay/token)",
            )
        }
        if (token.token.isBlank()) {
            throw HiPayException(
                code = HiPayErrorCode.SERVER,
                message = "Secure Vault returned an empty token (apple-pay/token)",
            )
        }
        reportTokenization(token)
        return token
    }

    /** The wallet's tokenization step, reported exactly as the card one is. */
    private fun reportTokenization(token: CardToken) {
        val session = CheckoutSession.current()
        monitoring.send(
            CheckoutData(
                event = CheckoutEvent.TOKENIZE,
                id = session.id,
                paymentMethod = token.brand?.lowercase(),
                cardCountry = token.country,
                monitoring = Monitoring(datePay = utcTimestamp()),
            ),
        )
    }
}

private fun CardToken.reusable(): CardToken = CardToken(
    token = token, requestId = requestId, cardId = cardId, multiUse = 1, brand = brand, pan = pan,
    cardHolder = cardHolder, cardExpiryMonth = cardExpiryMonth, cardExpiryYear = cardExpiryYear,
    issuer = issuer, country = country, domesticNetwork = domesticNetwork, cardType = cardType,
    cardCategory = cardCategory, forbiddenIssuerCountry = forbiddenIssuerCountry,
)

private val walletJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}
