package com.hipay.core.gateway.model

import com.hipay.card.recurring.minorUnitExponent
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Order creation request (FR4/FR12). Serialized as a form-urlencoded field
 * map (A2) with the exact legacy-mapper keys
 * (`HPFOrderRelatedRequestSerializationMapper.m`) — parity-locked against the
 * golden `order_request.json`.
 *
 * Amounts are strings in the ISO 4217 decimals of their currency, never doubles (architecture format pattern).
 */
public class OrderRequest(
    public val orderId: String,
    public val paymentProduct: String,
    public val amount: String,
    public val description: String,
    public val acceptUrl: String,
    public val declineUrl: String,
    public val pendingUrl: String,
    public val exceptionUrl: String,
    public val cancelUrl: String,
    public val operation: Operation = Operation.SALE,
    public val currency: String = "EUR",
    public val language: String = "en_GB",
    public val customerId: String? = null,
    public val ipAddress: String? = null,
    public val customer: CustomerInfo? = null,
    public val shippingAddress: CustomerInfo? = null,
    public val customData: Map<String, String> = emptyMap(),
    // Card payment fields (FR12) — appended only when a token is present.
    public val cardToken: String? = null,
    public val eci: Int = 7,
    public val authenticationIndicator: Int = 0,
    // This order takes part in a one-click flow: either it enrols a card-on-file (the payer asked
    // for the card to be saved, so the token is multi-use) or it pays FROM one already enrolled.
    // Both are declared, per the gateway contract — "including the first transaction and the
    // subsequent ones, you have to inform the one_click parameter at true value during the Order
    // request". It is NOT a recurring payment either way: the payer is present and initiates it, so
    // ECI stays 7 (9 is recurring/MIT) and `recurring_payment` is never sent.
    public val oneClick: Boolean = false,
) {
    private var extraFields: Map<String, String> = emptyMap()

    /**
     * The first payment of a subscription the payer enrols in (a customer-initiated transaction that
     * opens a recurring series): sends `recurring_payment=1` with the card token. Internal: only the
     * wallet enrolment sets it.
     */
    internal var recurringPayment: Boolean = false

    /**
     * Attaches optional gateway parameters and returns this same order, so the call reads as
     * `requestNewOrder(order.withOptions(options), signature)`. Calling it again replaces the previous
     * set; an option never overwrites a field this order already sets. See [OrderOptions].
     */
    public fun withOptions(options: OrderOptions): OrderRequest {
        extraFields = options.fields
        return this
    }

    // Amount is validated in toFields() (called inside the @Throws suspend
    // requestNewOrder), NOT in init: a Kotlin constructor that throws is not a
    // catchable error across the Kotlin/Native boundary — it would crash the
    // Swift host (same reason CallbackUrlParser.parse is @Throws). Validating
    // at field-build time surfaces a catchable HiPayException(VALIDATION).
    internal fun toFields(): Map<String, String> {
        requireAmountFormat(amount, currency)
        val fields = linkedMapOf(
            "orderid" to orderId,
            "payment_product" to paymentProduct,
            "operation" to operation.wireValue,
            "amount" to amount,
            "currency" to currency,
            "description" to description,
            "language" to language,
            "accept_url" to acceptUrl,
            "decline_url" to declineUrl,
            "pending_url" to pendingUrl,
            "exception_url" to exceptionUrl,
            "cancel_url" to cancelUrl,
            // Which SDK build produced this transaction — see [sdkSourceField].
            "source" to sdkSourceField(),
        )
        // The device's User-Agent, how the platform attributes a transaction to a device — emitted ONLY
        // when the platform can produce a real one. The gateway scores this field: a malformed value is
        // declined where an absent one completes.
        platformUserAgent()?.let { fields["http_user_agent"] = it }
        customerId?.let { fields["cid"] = it }
        ipAddress?.let { fields["ipaddr"] = it }
        if (customData.isNotEmpty()) {
            fields["custom_data"] = JsonObject(customData.mapValues { JsonPrimitive(it.value) }).toString()
        }
        customer?.let { fields.putAll(it.toFields()) }
        shippingAddress?.let { fields.putAll(it.toFields(prefix = "shipto_", personalInfoOnly = true)) }
        if (cardToken != null) {
            fields["cardtoken"] = cardToken
            fields["eci"] = eci.toString()
            fields["authentication_indicator"] = authenticationIndicator.toString()
            if (oneClick) {
                fields["one_click"] = "1"
            }
            if (recurringPayment) {
                fields["recurring_payment"] = "1"
            }
        }
        // Never over a field already set above — the second lock behind OrderOptions.RESERVED_FIELDS, so
        // a newly SDK-owned field silently wins instead of corrupting the order.
        extraFields.forEach { (key, value) -> if (key !in fields) fields[key] = value }
        return fields
    }

}

/**
 * The gateway amount contract: digits with exactly the ISO 4217 decimals of [currency], dot-separated,
 * sent as typed. Shared so a caller that must reject a bad amount BEFORE the order is built validates
 * against this exact rule instead of a copy of it — a wallet sheet mints a single-use token, so an
 * amount the order would refuse has to fail before the customer authorizes.
 */
internal fun requireAmountFormat(amount: String, currency: String) {
    val decimals = minorUnitExponent(currency)
    val format = if (decimals == 0) Regex("""\d+""") else Regex("""\d+\.\d{$decimals}""")
    if (!amount.matches(format)) {
        val example = if (decimals == 0) "10" else "10." + "0".repeat(decimals)
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "amount: must have exactly $decimals decimals for ${currency.uppercase()} (e.g. \"$example\")",
        )
    }
}
