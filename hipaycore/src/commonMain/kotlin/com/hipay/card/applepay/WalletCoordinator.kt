// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
package com.hipay.card.applepay

import com.hipay.card.model.CardToken
import com.hipay.card.recovery.PendingPaymentStore
import com.hipay.card.recovery.indeterminateAuthorizationOrRethrow
import com.hipay.card.recovery.provesNoAuthorizationOrder
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.isoString
import com.hipay.card.recurring.regularStartDate
import com.hipay.card.recurring.orderAmountMatches
import com.hipay.card.validation.CardNetwork
import com.hipay.card.validation.CardNetworks
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.GatewayClient
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.http.defaultHttpClientEngine
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.threeds.ThreeDSLauncher
import com.hipay.core.threeds.ThreeDSResolver
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Orchestrates a nominal Apple Pay payment (shared, no UI): wallet-tokenize → order → transaction.
 * The per-channel presentation layer captures the `PKPayment` token and calls [pay]; this engine is
 * platform-agnostic (a later Google Pay wallet can reuse it).
 *
 * Nominal path — biometric = SCA, so `eci=7` + `authentication_indicator=0` and no 3DS challenge;
 * a gateway that answers `forwarding` anyway is a step-up, handled by the caller. When
 * [HiPayApplePayConfig.applePayUsername] is present it routes BOTH the tokenize and the order through
 * that account (fixing the legacy asymmetry).
 */
public class WalletCoordinator internal constructor(
    private val config: HiPayConfig,
    private val engine: HttpClientEngine,
) {
    public constructor(config: HiPayConfig) : this(config, defaultHttpClientEngine())

    /**
     * Runs the payment for an already-authorized Apple Pay token.
     *
     * Submits exactly one order and never retries it: a payment whose outcome is unknown is reported
     * as such and left for the host to reconcile on the same `orderId`, because a silent resubmission
     * is the one way this SDK could authorize twice.
     *
     * @param paymentData the JSON string of `PKPayment.token.paymentData`.
     * @param applePayConfig the merchant Apple Pay config (credentials + optional dedicated account).
     * @param order the merchant order fields; the gateway redirect URLs are derived from
     *   [ApplePayOrder.redirectScheme].
     */
    @Throws(HiPayException::class, CancellationException::class)
    public suspend fun pay(
        paymentData: String,
        applePayConfig: HiPayApplePayConfig,
        order: ApplePayOrder,
    ): Transaction {
        val effectiveConfig = effectiveConfig(applePayConfig)

        val token = ApplePayTokenizer(effectiveConfig, engine)
            .tokenize(paymentData, applePayConfig.privateKeyPassword)

        val base = order.callbackBaseUrl
        val orderRequest = OrderRequest(
            orderId = order.orderId,
            paymentProduct = walletPaymentProduct(token),
            amount = order.amount,
            currency = order.currency,
            description = order.description,
            language = order.language,
            acceptUrl = "$base/accept",
            declineUrl = "$base/decline",
            pendingUrl = "$base/pending",
            exceptionUrl = "$base/exception",
            cancelUrl = "$base/cancel",
            cardToken = token.token,
            eci = 7,
            authenticationIndicator = 0,
        )
        order.options?.let { orderRequest.withOptions(it) }
        return GatewayClient(effectiveConfig, engine).requestNewOrder(orderRequest, order.signature)
    }

    /**
     * [pay] placing an `Authorization` the host's backend captures or cancels. The wallet token is
     * single-use and the order consumes it: no `multi_use`, no token update. The order is recorded in
     * [recovery] before it is sent; the caller writes the answer, outside its own deadline. A lost, 5xx or unreadable
     * answer may hide an order, so it is a pending transaction with its entry left open; a 4xx refusal
     * is thrown and its entry removed.
     */
    @OptIn(HiPayInternalApi::class)
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun authorize(
        paymentData: String,
        applePayConfig: HiPayApplePayConfig,
        order: ApplePayOrder,
        recovery: WalletRecovery,
    ): Transaction {
        val effectiveConfig = effectiveConfig(applePayConfig)

        val token = ApplePayTokenizer(effectiveConfig, engine)
            .tokenize(paymentData, applePayConfig.privateKeyPassword)

        val base = order.callbackBaseUrl
        val orderRequest = OrderRequest(
            orderId = order.orderId,
            paymentProduct = walletPaymentProduct(token),
            amount = order.amount,
            currency = order.currency,
            description = order.description,
            language = order.language,
            acceptUrl = "$base/accept",
            declineUrl = "$base/decline",
            pendingUrl = "$base/pending",
            exceptionUrl = "$base/exception",
            cancelUrl = "$base/cancel",
            operation = Operation.AUTHORIZATION,
            cardToken = token.token,
            eci = 7,
            authenticationIndicator = 0,
        )
        order.options?.let { orderRequest.withOptions(it) }

        // An entry kept from an earlier order with this id is never this call's to remove.
        var existed = false
        recovery.write {
            existed = it.contains(order.orderId)
            it.record(order.orderId, order.amount, order.currency, authorization = true)
        }
        val transaction = try {
            GatewayClient(effectiveConfig, engine).requestNewOrder(orderRequest, order.signature)
        } catch (e: HiPayException) {
            if (provesNoAuthorizationOrder(e) && !existed) {
                // A refusal proves no order exists: there is nothing to follow or recover.
                recovery.write { it.acknowledge(order.orderId) }
            }
            indeterminateAuthorizationOrRethrow(e)
        }
        return transaction
    }

    /**
     * The reusable HiPay token for a subscription, created through the same account as [pay]: the
     * dedicated Apple Pay one when configured. No order is placed.
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun reusableToken(paymentData: String, applePayConfig: HiPayApplePayConfig): CardToken =
        ApplePayTokenizer(effectiveConfig(applePayConfig), engine)
            .tokenizeReusable(paymentData, applePayConfig.privateKeyPassword)

    /**
     * Enrols an immediate subscription and places its first payment: [prepareFirstRecurring] then
     * [placeFirstRecurring].
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun payFirstRecurring(
        paymentData: String,
        applePayConfig: HiPayApplePayConfig,
        order: ApplePayOrder,
        terms: ResolvedRecurringTerms,
    ): RecurringFirstPaymentResult = placeFirstRecurring(
        applePayConfig,
        order,
        prepareFirstRecurring(paymentData, applePayConfig, order, terms),
    )

    /**
     * The first step of an immediate subscription's enrolment: [requireImmediateSale] again, as a
     * second lock behind the check before the sheet, then the reusable token. Returns the mandate as
     * known before the order, without a transaction reference, so the caller holds it whatever happens
     * to the order.
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun prepareFirstRecurring(
        paymentData: String,
        applePayConfig: HiPayApplePayConfig,
        order: ApplePayOrder,
        terms: ResolvedRecurringTerms,
    ): RecurringMandate {
        requireImmediateSale(terms, order.amount)
        return recurringMandate(paymentData, applePayConfig, terms)
    }

    /**
     * The token-only enrolment, for any plan: the reusable token and its mandate, and no order. The
     * merchant backend places the first payment and the next instalments with it, on the mandate's
     * `paymentProduct` (the network the nominal payment would use), from the schedule of [terms].
     * No transaction reference.
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun recurringMandate(
        paymentData: String,
        applePayConfig: HiPayApplePayConfig,
        terms: ResolvedRecurringTerms,
    ): RecurringMandate {
        val token = reusableToken(paymentData, applePayConfig)
        return RecurringMandate(
            token = token.token,
            brand = token.brand,
            domesticNetwork = token.domesticNetwork,
            paymentProduct = walletPaymentProduct(token),
            pan = token.pan,
            expiryMonth = token.cardExpiryMonth,
            expiryYear = token.cardExpiryYear,
            transactionReference = null,
            regularStartDate = terms.regularStartDate.isoString(),
            trialStartDate = terms.trial?.startDate?.isoString(),
            trialEndDate = terms.trial?.endDate?.isoString(),
        )
    }

    /**
     * Places the first payment for a [mandate] from [prepareFirstRecurring]: a Sale built as [pay]
     * builds its order, plus `recurring_payment=1`, on the same account. The outcome is decided on the
     * transaction state; a lost, 5xx or unreadable order response is pending, since the customer may
     * have been charged. A 4xx refusal (`API`, `CLIENT`) is thrown.
     * A deadline is not handled here: the caller that owns it maps it to pending, with the order id and
     * the mandate it already holds.
     */
    @Throws(HiPayException::class, CancellationException::class)
    internal suspend fun placeFirstRecurring(
        applePayConfig: HiPayApplePayConfig,
        order: ApplePayOrder,
        mandate: RecurringMandate,
    ): RecurringFirstPaymentResult {
        val base = order.callbackBaseUrl
        val orderRequest = OrderRequest(
            orderId = order.orderId,
            paymentProduct = mandate.paymentProduct,
            amount = order.amount,
            currency = order.currency,
            description = order.description,
            language = order.language,
            acceptUrl = "$base/accept",
            declineUrl = "$base/decline",
            pendingUrl = "$base/pending",
            exceptionUrl = "$base/exception",
            cancelUrl = "$base/cancel",
            cardToken = mandate.token,
            eci = 7,
            authenticationIndicator = 0,
        )
        orderRequest.recurringPayment = true
        order.options?.let { orderRequest.withOptions(it) }

        val transaction = try {
            GatewayClient(effectiveConfig(applePayConfig), engine).requestNewOrder(orderRequest, order.signature)
        } catch (e: HiPayException) {
            // Only a 4xx refusal proves no Sale; no answer, a 5xx or an unreadable one may hide one.
            if (e.code != HiPayErrorCode.NETWORK && e.code != HiPayErrorCode.SERVER) throw e
            return RecurringFirstPaymentResult.Pending(order.orderId, transaction = null, mandate = mandate)
        }
        val withReference = mandate.withReference(transaction.transactionReference)
        return when (transaction.state) {
            TransactionState.COMPLETED -> RecurringFirstPaymentResult.Accepted(transaction, withReference)
            TransactionState.DECLINED -> RecurringFirstPaymentResult.Declined(transaction)
            TransactionState.PENDING -> RecurringFirstPaymentResult.Pending(order.orderId, transaction, withReference)
            TransactionState.FORWARDING -> RecurringFirstPaymentResult.ChallengeRequired(transaction, withReference)
            TransactionState.ERROR -> RecurringFirstPaymentResult.NotCompleted(transaction)
        }
    }

    /**
     * The resolver for an authentication step-up on a wallet payment. Built here so the challenge is
     * confirmed through the SAME account and HTTP engine that created the order — reading the
     * transaction back on the classic account after ordering on the dedicated Apple Pay one would fail
     * to confirm a payment that did go through.
     */
    internal fun threeDSResolver(
        applePayConfig: HiPayApplePayConfig,
        launcher: ThreeDSLauncher,
    ): ThreeDSResolver = ThreeDSResolver(GatewayClient(effectiveConfig(applePayConfig), engine), launcher)

    /**
     * Route tokenize + order through the dedicated Apple Pay account when configured, else the classic
     * account (same credentials on both calls — no legacy asymmetry).
     */
    private fun effectiveConfig(applePayConfig: HiPayApplePayConfig): HiPayConfig =
        applePayAccountConfig(config, applePayConfig)
}

/**
 * The pending-payment store of an Apple Pay authorization, opened on first write. Every write runs on
 * one background thread, off PassKit's main thread, and a store failure never fails the payment.
 */
internal class WalletRecovery(
    private val open: () -> PendingPaymentStore,
    private val dispatcher: CoroutineDispatcher = walletRecoveryDispatcher(),
) {
    private var store: PendingPaymentStore? = null

    suspend fun write(block: (PendingPaymentStore) -> Unit) {
        try {
            withContext(dispatcher) { block(store ?: open().also { store = it }) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Recovery is a convenience: the payment's own outcome is reported regardless.
        }
    }

    /** Writes the outcome [transaction] carries for [orderId]; its status decides whether the entry stays open. */
    @OptIn(HiPayInternalApi::class)
    suspend fun complete(orderId: String, transaction: Transaction) {
        write { it.complete(orderId, transaction.transactionReference, transaction.state, transaction.status) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun walletRecoveryDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

/**
 * Whether the SDK may place the first payment of [terms] for [orderAmount], checked before the sheet
 * opens: an immediate plan (`simple`, or `bounded` starting now: their total is the regular amount), a
 * currency without 3 decimals, and an order for the amount the sheet shows.
 */
@Throws(HiPayException::class, CancellationException::class)
internal fun requireImmediateSale(terms: ResolvedRecurringTerms, orderAmount: String) {
    val immediate = terms.plan == RecurringPlan.SIMPLE ||
        (terms.plan == RecurringPlan.BOUNDED && terms.regular.startDate == null)
    if (!immediate) {
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "Apple Pay recurring: a ${terms.plan.name.lowercase()} plan is not an immediate plan; " +
                "no first payment is placed",
        )
    }
    requireSaleCurrency(terms.total.exponent)
    if (!orderAmountMatches(orderAmount, terms.total)) {
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "Apple Pay recurring: order.amount must equal the total due today",
        )
    }
}

/** A currency with 3 decimals cannot be charged by the SDK in a recurring Sale. */
@Throws(HiPayException::class, CancellationException::class)
internal fun requireSaleCurrency(exponent: Int) {
    if (exponent == THREE_DECIMALS) {
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "Apple Pay recurring: currency with 3 decimals is not supported for a payment placed by the SDK",
        )
    }
}

private const val THREE_DECIMALS = 3

/**
 * The `payment_product` for a wallet order, derived from the token's **resolved brand**: prefer a
 * known domestic co-brand (`domestic_network`, e.g. CB/BCMC) over the international brand, mirroring
 * the web hosted-fields tokenize response. Only the one resolved network is transmitted; the
 * non-selected co-brand is not.
 *
 * A brand the SDK does not map is passed through as-is (trimmed, lowercased) rather than replaced by
 * a default. Unlike card entry — where an unrecognized brand is only a local UI guess — here the
 * brand is what the Secure Vault resolved for the wallet token, so substituting another network would
 * misdeclare the instrument to the gateway; letting the gateway reject an unknown code is the
 * truthful outcome. A response carrying no brand at all is unusable and fails.
 */
@Throws(HiPayException::class, CancellationException::class)
internal fun walletPaymentProduct(token: CardToken): String {
    val resolved = token.domesticNetwork?.takeIf { CardNetworks.fromApiBrand(it) != null }
        ?: token.brand
    return when (CardNetworks.fromApiBrand(resolved)) {
        CardNetwork.VISA -> "visa"
        CardNetwork.MASTERCARD -> "mastercard"
        CardNetwork.AMEX -> "american-express"
        CardNetwork.MAESTRO -> "maestro"
        CardNetwork.CB -> "cb"
        CardNetwork.BCMC -> "bcmc"
        CardNetwork.UNKNOWN, null -> resolved?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: throw HiPayException(
                code = HiPayErrorCode.SERVER,
                message = "Secure Vault returned no card brand for the wallet token",
            )
    }
}
