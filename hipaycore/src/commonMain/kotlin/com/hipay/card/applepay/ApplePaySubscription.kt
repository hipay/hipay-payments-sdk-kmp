// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
package com.hipay.card.applepay

import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.minorUnitExponent
import com.hipay.card.recurring.resolveRecurringTerms
import com.hipay.card.recurring.toDecimalString
import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.gateway.model.requireAmountFormat
import com.hipay.core.threeds.ThreeDSResolver
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException

/** The sheet of a subscription and the checked terms it shows, once every check before the sheet passed. */
internal class SubscriptionSheet(val sheet: ApplePaySheetRequest, val terms: ResolvedRecurringTerms)

/**
 * The checks before a subscription sheet whose first payment the SDK places, in order: iOS 16, the
 * config, the order (its currency before its amount), the terms, the Sale itself, then the networks
 * [routableNetworks] returns for the currency. A failing check shows and calls nothing after it.
 */
@Throws(HiPayException::class, CancellationException::class)
internal suspend fun prepareSubscriptionSheet(
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    terms: RecurringTerms,
    referenceDate: String,
    recurringSupported: Boolean,
    routableNetworks: suspend (currency: String) -> List<CardNetwork>,
): SubscriptionSheet {
    if (!recurringSupported) throw recurringRequiresIOS16()
    applePayConfig.ensureValid()
    order.ensureValid()
    val (currency, _) = requireSheetCodes(order.currency, order.countryCode)
    // Before the amount format, so a 3-decimal amount in such a currency is refused on the currency.
    requireSaleCurrency(minorUnitExponent(currency))
    requireAmountFormat(order.amount, currency)
    val resolved = resolveRecurringTerms(terms, currency, referenceDate)
    requireImmediateSale(resolved, order.amount)
    val networks = applePayConfig.selectableNetworks(routableNetworks(order.currency))
    val sheet = applePaySheetRequest(applePayConfig, networks, order.amount, order.currency, order.countryCode)
    return SubscriptionSheet(sheet, resolved)
}

/**
 * The checks before a token-only subscription sheet, in order: iOS 16, the config, the codes, the
 * terms, then the networks. The sheet's amount is the total due today, in the currency's own decimals:
 * there is no order, so the order amount format does not apply.
 */
@Throws(HiPayException::class, CancellationException::class)
internal suspend fun prepareTokenOnlySheet(
    applePayConfig: HiPayApplePayConfig,
    terms: RecurringTerms,
    referenceDate: String,
    currency: String,
    countryCode: String,
    recurringSupported: Boolean,
    routableNetworks: suspend (currency: String) -> List<CardNetwork>,
): SubscriptionSheet {
    if (!recurringSupported) throw recurringRequiresIOS16()
    applePayConfig.ensureValid()
    val (currencyCode, country) = requireSheetCodes(currency, countryCode)
    val resolved = resolveRecurringTerms(terms, currencyCode, referenceDate)
    val networks = applePayConfig.selectableNetworks(routableNetworks(currency))
    requireSelectableNetworks(networks)
    val sheet = ApplePaySheetRequest(
        merchantIdentifier = applePayConfig.merchantIdentifier,
        merchantDisplayName = applePayConfig.merchantDisplayName,
        supportedNetworks = networks,
        amount = resolved.total.toDecimalString(),
        currencyCode = currencyCode,
        countryCode = country,
    )
    return SubscriptionSheet(sheet, resolved)
}

internal fun recurringRequiresIOS16() = HiPayException(
    code = HiPayErrorCode.VALIDATION,
    message = "Apple Pay recurring: requires iOS 16",
)

// The token never arrived within the deadline, or the sheet went away first: no mandate, no order.
private fun tokenNotObtained() = HiPayException(
    code = HiPayErrorCode.NETWORK,
    message = "Apple Pay recurring: the reusable token was not obtained in time",
)

/**
 * A subscription whose first payment the SDK places: the reusable token, then the Sale, both within
 * the deadline, then the outcome or a step-up. The deadline's phase decides: still in the token, an
 * error and no order; in the order, pending with the mandate, since the customer may have been charged.
 */
internal class SubscriptionAuthorization(
    private val coordinator: WalletCoordinator,
    private val resolver: ThreeDSResolver,
    private val applePayConfig: HiPayApplePayConfig,
    private val order: ApplePayOrder,
    private val terms: ResolvedRecurringTerms,
    private val deadlineMs: Long = WALLET_PAYMENT_DEADLINE_MS,
) : WalletAuthorization<ApplePaySubscriptionResult> {

    private val amountDue = terms.total.toDecimalString()

    // Known once the token is: from then on the order may exist.
    private var mandate: RecurringMandate? = null

    // A token was obtained on this sheet: a further authorization must not get another or place another order.
    private var tokenObtained = false

    // The sheet went away before the token and was answered "no order": the Sale must never follow.
    private var abandoned = false

    override suspend fun authorize(paymentData: String?): WalletVerdict<ApplePaySubscriptionResult> {
        if (tokenObtained) return WalletVerdict(succeeded = false)
        mandate = null
        if (paymentData.isNullOrEmpty()) throw unreadablePaymentToken()
        val first = try {
            withTimeout(deadlineMs) {
                val prepared = coordinator.prepareFirstRecurring(paymentData, applePayConfig, order, terms)
                tokenObtained = true
                if (abandoned) throw tokenNotObtained()
                mandate = prepared
                coordinator.placeFirstRecurring(applePayConfig, order, prepared)
            }
        } catch (_: TimeoutCancellationException) {
            return WalletVerdict(succeeded = false, outcome = interrupted())
        }
        return when (first) {
            is RecurringFirstPaymentResult.Accepted ->
                WalletVerdict(succeeded = true, outcome = accepted(first.transaction, first.mandate))
            is RecurringFirstPaymentResult.ChallengeRequired ->
                if (resolver.willPresentChallenge(first.transaction)) {
                    WalletVerdict(succeeded = true, stepUp = SubscriptionStepUp(first.transaction, first.mandate))
                } else {
                    // Forwarding without a challenge to present: as the nominal payment, not completed.
                    WalletVerdict(succeeded = false, outcome = ApplePaySubscriptionResult.NotCompleted(first.transaction))
                }
            is RecurringFirstPaymentResult.Declined ->
                WalletVerdict(succeeded = false, outcome = ApplePaySubscriptionResult.Declined(first.transaction))
            is RecurringFirstPaymentResult.Pending ->
                WalletVerdict(succeeded = false, outcome = pending(first.transaction, first.mandate))
            is RecurringFirstPaymentResult.NotCompleted ->
                WalletVerdict(succeeded = false, outcome = ApplePaySubscriptionResult.NotCompleted(first.transaction))
        }
    }

    override fun interrupted(): ApplePaySubscriptionResult {
        mandate?.let { return pending(transaction = null, mandate = it) }
        abandoned = true
        throw tokenNotObtained()
    }

    override fun cancelled(): ApplePaySubscriptionResult = ApplePaySubscriptionResult.Cancelled

    private fun accepted(transaction: Transaction, mandate: RecurringMandate) =
        ApplePaySubscriptionResult.Accepted(transaction, mandate, amountDue, terms.currency)

    private fun pending(transaction: Transaction?, mandate: RecurringMandate) =
        ApplePaySubscriptionResult.Pending(order.orderId, transaction, mandate, amountDue, terms.currency)

    private inner class SubscriptionStepUp(
        private val challenged: Transaction,
        private val mandate: RecurringMandate,
    ) : WalletStepUp<ApplePaySubscriptionResult> {

        override suspend fun resolve(): ApplePaySubscriptionResult {
            val final = try {
                resolver.resolve(challenged, order.redirectScheme.trim(), order.signature)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // As the nominal payment: a state that cannot be read is indeterminate, never a failure.
                Transaction.verificationPending(challenged.transactionReference)
            }
            val withReference = mandate.withReference(final.transactionReference ?: mandate.transactionReference)
            return when (final.state) {
                TransactionState.COMPLETED -> accepted(final, withReference)
                TransactionState.DECLINED -> ApplePaySubscriptionResult.Declined(final)
                TransactionState.PENDING -> pending(final, withReference)
                // Still forwarding once resolved means the customer abandoned the challenge.
                TransactionState.FORWARDING, TransactionState.ERROR -> ApplePaySubscriptionResult.NotCompleted(final)
            }
        }

        override fun unresolved(): ApplePaySubscriptionResult =
            pending(Transaction.verificationPending(challenged.transactionReference), mandate)
    }
}

/**
 * A token-only subscription: the reusable token within the deadline and its mandate, never an order.
 * Without a token in time, or with the sheet gone first, there is no mandate: an error.
 */
internal class TokenOnlyAuthorization(
    private val coordinator: WalletCoordinator,
    private val applePayConfig: HiPayApplePayConfig,
    private val terms: ResolvedRecurringTerms,
    private val deadlineMs: Long = WALLET_PAYMENT_DEADLINE_MS,
) : WalletAuthorization<ApplePaySubscriptionTokenResult> {

    // A token was obtained on this sheet: a further authorization must not get another.
    private var tokenObtained = false

    override suspend fun authorize(paymentData: String?): WalletVerdict<ApplePaySubscriptionTokenResult> {
        if (tokenObtained) return WalletVerdict(succeeded = false)
        if (paymentData.isNullOrEmpty()) throw unreadablePaymentToken()
        val mandate = try {
            withTimeout(deadlineMs) { coordinator.recurringMandate(paymentData, applePayConfig, terms) }
        } catch (_: TimeoutCancellationException) {
            throw tokenNotObtained()
        }
        tokenObtained = true
        val enrolled = ApplePaySubscriptionTokenResult.Enrolled(mandate, terms.total.toDecimalString(), terms.currency)
        return WalletVerdict(succeeded = true, outcome = enrolled)
    }

    override fun interrupted(): ApplePaySubscriptionTokenResult = throw tokenNotObtained()

    override fun cancelled(): ApplePaySubscriptionTokenResult = ApplePaySubscriptionTokenResult.Cancelled
}
