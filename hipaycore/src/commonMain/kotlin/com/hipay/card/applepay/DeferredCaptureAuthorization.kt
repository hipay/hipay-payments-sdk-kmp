// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
package com.hipay.card.applepay

import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.threeds.ThreeDSResolver
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException

/**
 * An `Authorization` the host's backend captures or cancels: [WalletCoordinator.authorize] within the
 * deadline, then the outcome or a step-up, as the nominal payment. Every answer the SDK observes is
 * written to [recovery] outside the deadline, so the entry tells an open authorization from a closed
 * one even when the budget runs out right after the answer.
 */
internal class DeferredCaptureAuthorization(
    private val coordinator: WalletCoordinator,
    private val resolver: ThreeDSResolver,
    private val applePayConfig: HiPayApplePayConfig,
    private val order: ApplePayOrder,
    private val recovery: WalletRecovery,
    private val deadlineMs: Long = WALLET_PAYMENT_DEADLINE_MS,
) : WalletAuthorization<ApplePayPaymentResult> {

    override suspend fun authorize(paymentData: String?): WalletVerdict<ApplePayPaymentResult> = try {
        if (paymentData.isNullOrEmpty()) throw unreadablePaymentToken()
        val tx = withTimeout(deadlineMs) {
            coordinator.authorize(
                paymentData = paymentData,
                applePayConfig = applePayConfig,
                order = order,
                recovery = recovery,
            )
        }
        val verdict = when {
            tx.state == TransactionState.COMPLETED ->
                WalletVerdict(succeeded = true, outcome = ApplePayPaymentResult.Completed(tx))
            // A challenge cannot be presented over the sheet: complete it, resolve after it dismissed.
            resolver.willPresentChallenge(tx) -> WalletVerdict(succeeded = true, stepUp = DeferredCaptureStepUp(tx))
            else -> WalletVerdict(succeeded = false, outcome = tx.toApplePayPaymentResult(order.orderId))
        }
        // Outside the deadline and any cancellation: a known answer is always written.
        withContext(NonCancellable) { recovery.complete(order.orderId, tx) }
        verdict
    } catch (_: TimeoutCancellationException) {
        // Past the deadline the order may exist: indeterminate, its entry left open.
        WalletVerdict(succeeded = false, outcome = indeterminate())
    }

    // The sheet went away while the order was running: it may exist, so this is not a cancel.
    override fun interrupted(): ApplePayPaymentResult = indeterminate()

    // Nothing was authorized and nothing recorded: the customer dismissed the sheet.
    override fun cancelled(): ApplePayPaymentResult = ApplePayPaymentResult.Cancelled

    private inner class DeferredCaptureStepUp(private val challenged: Transaction) : WalletStepUp<ApplePayPaymentResult> {

        override suspend fun resolve(): ApplePayPaymentResult {
            val final = try {
                resolver.resolve(challenged, order.redirectScheme.trim(), order.signature)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                Transaction.verificationPending(challenged.transactionReference)
            }
            val outcome = final.toApplePayPaymentResult(order.orderId)
            // The order's own answer was `forwarding`: record what the challenge settled.
            withContext(NonCancellable) { recovery.complete(order.orderId, final) }
            return outcome
        }

        override fun unresolved(): ApplePayPaymentResult = indeterminate(challenged.transactionReference)
    }

    private fun indeterminate(reference: String? = null) = ApplePayPaymentResult.Pending(
        transaction = Transaction.verificationPending(reference),
        orderId = order.orderId,
    )
}
