// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import com.hipay.core.gateway.model.Transaction

/**
 * What the merchant backend needs to charge the next instalments of a subscription: the reusable
 * token and the card it stands for, from the tokenization, and the first payment when the SDK placed it.
 *
 * @property paymentProduct the `payment_product` of the first payment, placed by the SDK or by the
 *   backend, and of every next instalment: the first payment's reference belongs to that network, and
 *   on a co-badged card the other network may refuse them.
 * @property transactionReference the first payment's reference; absent when the SDK placed no payment
 *   or when its response was lost.
 * @property regularStartDate the day of the first regular instalment (`yyyy-MM-dd`): the trial end, the
 *   start the merchant set, or the day of the enrolment. The backend schedules the instalments from it.
 * @property trialStartDate the first day of the trial (`yyyy-MM-dd`), the day of the enrolment; null without a trial.
 * @property trialEndDate the last day of the trial (`yyyy-MM-dd`), the same day as [regularStartDate];
 *   null without a trial.
 */
internal class RecurringMandate(
    val token: String,
    val brand: String?,
    val domesticNetwork: String?,
    val paymentProduct: String,
    val pan: String?,
    val expiryMonth: String?,
    val expiryYear: String?,
    val transactionReference: String?,
    val regularStartDate: String?,
    val trialStartDate: String?,
    val trialEndDate: String?,
) {
    fun withReference(reference: String?): RecurringMandate = RecurringMandate(
        token, brand, domesticNetwork, paymentProduct, pan, expiryMonth, expiryYear, reference,
        regularStartDate, trialStartDate, trialEndDate,
    )
}

/** The outcome of a subscription's first payment, decided on the transaction state. */
internal sealed class RecurringFirstPaymentResult {

    /** Captured (or capture requested): the subscription is active. */
    class Accepted(val transaction: Transaction, val mandate: RecurringMandate) : RecurringFirstPaymentResult()

    /** The issuer refused the payment; no mandate. */
    class Declined(val transaction: Transaction) : RecurringFirstPaymentResult()

    /**
     * Not yet known: the gateway reported `pending`, or the order response was lost (no [transaction]).
     * The customer may have been charged, so the backend reconciles on [orderId] with the [mandate].
     */
    class Pending(
        val orderId: String,
        val transaction: Transaction?,
        val mandate: RecurringMandate,
    ) : RecurringFirstPaymentResult()

    /** The gateway asks for an authentication challenge; returned as is, unresolved. */
    class ChallengeRequired(val transaction: Transaction, val mandate: RecurringMandate) : RecurringFirstPaymentResult()

    /** A gateway-reported error: the payment did not go through; no mandate. */
    class NotCompleted(val transaction: Transaction) : RecurringFirstPaymentResult()
}
