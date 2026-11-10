// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
package com.hipay.card.applepay

import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.threeds.ThreeDSResolver
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a wallet flow does once the customer authorized, without the sheet itself: the presenter hands
 * the payment data in, completes the sheet as the [WalletVerdict] says and reports the outcome. One
 * implementation per flow, each testable without PassKit.
 */
internal interface WalletAuthorization<R : Any> {

    /** Runs the flow for [paymentData], null or empty when the wallet's payload was unreadable. */
    suspend fun authorize(paymentData: String?): WalletVerdict<R>

    /** The outcome when the sheet went away while [authorize] was still running; may throw. */
    fun interrupted(): R

    /** The outcome when the customer closed the sheet without authorizing. */
    fun cancelled(): R
}

/**
 * How the sheet completes ([succeeded]) and what the flow reports: an [outcome] now, or a [stepUp] to
 * resolve once the sheet has dismissed.
 */
internal class WalletVerdict<out R : Any>(
    val succeeded: Boolean,
    val outcome: R? = null,
    val stepUp: WalletStepUp<R>? = null,
)

/** An authentication challenge, presented after the sheet. */
internal interface WalletStepUp<out R : Any> {

    /** Presents the challenge and maps its final state. */
    suspend fun resolve(): R

    /** The outcome when the resolution could not finish: the order exists, so it is indeterminate. */
    fun unresolved(): R
}

/**
 * How long the tokenize → order chain may take before the sheet is completed without a verdict.
 *
 * Squeezed from both sides: answer after PassKit's ~30s limit and it stops calling the delegate at all,
 * leaving the payer unable to close the sheet; cut too close to a real order (~12s measured) and a slow
 * network yields a spurious [ApplePayPaymentResult.Pending]. Exceeding it is never reported as a
 * failure — the order may exist, so the outcome is indeterminate and carries the order id.
 */
internal const val WALLET_PAYMENT_DEADLINE_MS = 20_000L

/** The wallet's payload could not be read: sending an empty token would only earn an opaque backend error. */
internal fun unreadablePaymentToken() = HiPayException(
    code = HiPayErrorCode.CLIENT,
    message = "Apple Pay returned an unreadable payment token",
)

/** The nominal payment: [WalletCoordinator.pay] within the deadline, then the outcome or a step-up. */
internal class NominalAuthorization(
    private val coordinator: WalletCoordinator,
    private val resolver: ThreeDSResolver,
    private val applePayConfig: HiPayApplePayConfig,
    private val order: ApplePayOrder,
    private val deadlineMs: Long = WALLET_PAYMENT_DEADLINE_MS,
) : WalletAuthorization<ApplePayPaymentResult> {

    override suspend fun authorize(paymentData: String?): WalletVerdict<ApplePayPaymentResult> = try {
        if (paymentData.isNullOrEmpty()) throw unreadablePaymentToken()
        val tx = withTimeout(deadlineMs) {
            coordinator.pay(
                paymentData = paymentData,
                applePayConfig = applePayConfig,
                order = order,
            )
        }
        when {
            tx.state == TransactionState.COMPLETED ->
                WalletVerdict(succeeded = true, outcome = ApplePayPaymentResult.Completed(tx))
            // The gateway wants an authentication challenge. It cannot be presented over the
            // sheet, so complete the sheet now and resolve it once the sheet has dismissed.
            resolver.willPresentChallenge(tx) -> WalletVerdict(succeeded = true, stepUp = NominalStepUp(tx))
            // Declined, errored, or gateway-reported pending: the sheet must show a failure,
            // not a checkmark — but this is a result, not an exception.
            else -> WalletVerdict(succeeded = false, outcome = tx.toApplePayPaymentResult(order.orderId))
        }
    } catch (_: TimeoutCancellationException) {
        // Past the deadline the order may well have been created: reporting a failure would be
        // a lie, so the outcome is explicitly indeterminate. No reference is available (the
        // order call never answered), so the outcome carries the order id the host supplied —
        // its only handle on the payment.
        WalletVerdict(succeeded = false, outcome = indeterminate())
    }

    // The sheet went away while the order was still running — PassKit tears it down on its own past
    // roughly half a minute, ahead of our own deadline. The payment may have been accepted, so this is
    // indeterminate, not a cancel; the outcome the in-flight call is about to produce can no longer be
    // reported.
    override fun interrupted(): ApplePayPaymentResult = indeterminate()

    // Nothing was ever authorized → the customer dismissed the sheet. Not an error.
    override fun cancelled(): ApplePayPaymentResult = ApplePayPaymentResult.Cancelled

    private inner class NominalStepUp(private val challenged: Transaction) : WalletStepUp<ApplePayPaymentResult> {

        override suspend fun resolve(): ApplePayPaymentResult {
            val final = try {
                resolver.resolve(challenged, order.redirectScheme.trim(), order.signature)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // The resolver already degrades an unreadable state to a pending snapshot;
                // anything else that fails here is equally indeterminate — never report a
                // possible capture as failed.
                Transaction.verificationPending(challenged.transactionReference)
            }
            return final.toApplePayPaymentResult(order.orderId)
        }

        // The wallet already authorized and the order exists, so an unresolved challenge is
        // indeterminate — never a cancel.
        override fun unresolved(): ApplePayPaymentResult = indeterminate(challenged.transactionReference)
    }

    /** The indeterminate outcome, carrying whatever identifies the payment: a reference when the order
     *  answered with one, and always the order id the host can reconcile on server-side. */
    private fun indeterminate(reference: String? = null) = ApplePayPaymentResult.Pending(
        transaction = Transaction.verificationPending(reference),
        orderId = order.orderId,
    )
}
