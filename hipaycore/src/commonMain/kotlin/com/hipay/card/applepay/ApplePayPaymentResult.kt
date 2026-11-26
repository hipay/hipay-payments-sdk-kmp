// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState

/**
 * The outcome of an Apple Pay payment or authorization. A closed sheet and a decline are results, not
 * errors; exceptions are kept for invalid input or a gateway the SDK could not reach.
 */
public sealed class ApplePayPaymentResult {

    /**
     * The gateway finished the order: captured for a sale, authorized (status `116`) for an authorization.
     *
     * @property transaction the final transaction.
     */
    public class Completed internal constructor(public val transaction: Transaction) : ApplePayPaymentResult()

    /**
     * The issuer refused the payment.
     *
     * @property transaction the declined transaction.
     */
    public class Declined internal constructor(public val transaction: Transaction) : ApplePayPaymentResult()

    /**
     * Not known yet: the gateway reported `pending`, or the SDK could not confirm the state. The customer
     * may have been charged: never treat it as a failure, and reconcile before paying again.
     *
     * @property transaction what is known; re-query it when it has a transaction reference.
     * @property orderId your order id, the only handle when the order call never answered.
     */
    public class Pending internal constructor(
        public val transaction: Transaction,
        public val orderId: String? = null,
    ) : ApplePayPaymentResult()

    /**
     * The gateway answered without completing nor declining: an abandoned authentication or a gateway error.
     *
     * @property transaction see its `state` and `reason`.
     */
    public class NotCompleted internal constructor(public val transaction: Transaction) : ApplePayPaymentResult()

    /** The customer closed the sheet without authorizing: no order, nothing failed. */
    public object Cancelled : ApplePayPaymentResult()
}

// A FORWARDING state here means the challenge was abandoned (not completed), never indeterminate.
// [orderId] is kept on Pending only, where it may be the only handle on the payment.
internal fun Transaction.toApplePayPaymentResult(orderId: String? = null): ApplePayPaymentResult = when (state) {
    TransactionState.COMPLETED -> ApplePayPaymentResult.Completed(this)
    TransactionState.DECLINED -> ApplePayPaymentResult.Declined(this)
    TransactionState.PENDING -> ApplePayPaymentResult.Pending(this, orderId)
    TransactionState.FORWARDING, TransactionState.ERROR -> ApplePayPaymentResult.NotCompleted(this)
}

/**
 * The outcome of an Apple Pay authorization. No token is returned: the wallet token is single-use and
 * the order consumed it; your backend captures or cancels with the transaction reference.
 *
 * @property result the outcome; on `Completed`, the transaction `status` is `116` once authorized.
 */
public class HiPayApplePayAuthorization internal constructor(public val result: ApplePayPaymentResult) {
    override fun toString(): String = "HiPayApplePayAuthorization(result=${result::class.simpleName})"
}
