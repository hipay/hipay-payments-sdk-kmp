// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import com.hipay.core.gateway.model.Transaction

/**
 * The outcome of an Apple Pay subscription whose first payment the SDK places, decided on the
 * transaction state, never on the HTTP code. A cancel and a decline are results, not errors; a
 * [com.hipay.core.HiPayException] is reserved for invalid input, for a reusable token that could not
 * be obtained, in which case no order was placed, and for an order the gateway refused (`API`,
 * `CLIENT`).
 *
 * [Accepted] and [Pending] carry the amount due today and its currency, as the sheet showed them, so
 * the app can pass on to its backend what the customer accepted.
 */
public sealed class ApplePaySubscriptionResult {

    /** The first payment went through: the subscription is active. */
    public class Accepted internal constructor(
        public val transaction: Transaction,
        public val mandate: RecurringMandate,
        public val amountDue: String,
        public val currency: String,
    ) : ApplePaySubscriptionResult()

    /** The issuer refused the first payment; no mandate. */
    public class Declined internal constructor(public val transaction: Transaction) : ApplePaySubscriptionResult()

    /**
     * Not yet known: the gateway reported `pending`, or the order response was lost, came too late, was
     * a server error or could not be read (no [transaction] then). The customer may have been charged: do not place the payment again, let the
     * backend reconcile on [orderId] with the [mandate].
     */
    public class Pending internal constructor(
        public val orderId: String,
        public val transaction: Transaction?,
        public val mandate: RecurringMandate,
        public val amountDue: String,
        public val currency: String,
    ) : ApplePaySubscriptionResult()

    /** The payment did not go through: an abandoned authentication challenge or a gateway error; no mandate. */
    public class NotCompleted internal constructor(public val transaction: Transaction) : ApplePaySubscriptionResult()

    /** The customer closed the sheet without authorizing: no order, no mandate. */
    public object Cancelled : ApplePaySubscriptionResult()
}

/**
 * The outcome of a token-only Apple Pay subscription: the SDK places no payment, the merchant backend
 * places the first one with the mandate. A token that could not be obtained is a
 * [com.hipay.core.HiPayException], with no mandate.
 */
public sealed class ApplePaySubscriptionTokenResult {

    /** The reusable token is valid. [amountDue] and [currency] are what the sheet showed as due today. */
    public class Enrolled internal constructor(
        public val mandate: RecurringMandate,
        public val amountDue: String,
        public val currency: String,
    ) : ApplePaySubscriptionTokenResult()

    /** The customer closed the sheet without authorizing: no mandate. */
    public object Cancelled : ApplePaySubscriptionTokenResult()
}
