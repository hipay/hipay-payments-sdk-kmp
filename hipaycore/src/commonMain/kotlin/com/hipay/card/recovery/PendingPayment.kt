// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.recovery

import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi

/**
 * A payment this device launched and that the host has not acknowledged yet.
 *
 * Keyed on [orderId] — the id the host passed to `pay()`, never a HiPay transaction reference. That
 * is the only identifier known before the order leaves the device, so it is the only one that
 * survives a lost response, and it is what the host already reconciles on.
 *
 * @property lastState the last state observed, `PENDING` while the order has not been answered.
 * @property referenceKnown whether HiPay answered with a transaction reference. False means the
 *   order's response was lost before one arrived — the payment is still recoverable, the gateway
 *   finding it from [orderId] itself.
 * @property status the gateway status last observed (`116` authorized, `118` captured…), null until
 *   the order is answered.
 * @property isAuthorization whether the order was an `Authorization` your backend captures itself.
 * @property isOpen whether the entry is still unresolved: for an authorization, not yet captured,
 *   cancelled or refused. Read this rather than interpreting [status] yourself.
 */
public class HiPayPendingPayment(
    public val orderId: String,
    public val lastState: TransactionState,
    public val amount: String,
    public val currency: String,
    public val createdAt: Long,
    public val referenceKnown: Boolean,
) {
    public var status: String? = null
        private set

    public var isAuthorization: Boolean = false
        private set

    // Decided by the store's terminal rule; the default covers an instance built by a host.
    public var isOpen: Boolean = !lastState.isTerminal()
        private set

    // A secondary constructor keeps the public one, and its binary signature, unchanged.
    internal constructor(
        orderId: String,
        lastState: TransactionState,
        amount: String,
        currency: String,
        createdAt: Long,
        referenceKnown: Boolean,
        status: String?,
        isOpen: Boolean,
        isAuthorization: Boolean,
    ) : this(orderId, lastState, amount, currency, createdAt, referenceKnown) {
        this.status = status
        this.isOpen = isOpen
        this.isAuthorization = isAuthorization
    }

    // The reference is deliberately absent, and so is anything that could rebuild a payment.
    override fun toString(): String =
        "HiPayPendingPayment(orderId=$orderId, lastState=$lastState, status=$status, isOpen=$isOpen, " +
            "amount=$amount $currency, createdAt=$createdAt, referenceKnown=$referenceKnown)"
}

/** A payment left unanswered is kept this long — seven days. */
public const val DEFAULT_PENDING_PAYMENT_TTL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

/** A payment that reached a terminal state is kept this long after it — forty-eight hours. */
public const val DEFAULT_RESOLVED_PAYMENT_TTL_MILLIS: Long = 48L * 60 * 60 * 1000

/**
 * Per-merchant, per-environment namespace for the recovery entry, built exactly like the saved-card
 * one so the two never collide and neither bleeds across accounts or environments.
 */
public fun pendingPaymentNamespace(config: HiPayConfig): String {
    val user = config.username
    return "com.hipay.pendingpayments.v1.${config.environment.name}.${user.length}.$user"
}

/** A state the gateway will not move away from on its own. */
internal fun TransactionState.isTerminal(): Boolean =
    this == TransactionState.COMPLETED || this == TransactionState.DECLINED || this == TransactionState.ERROR

/**
 * What to make of a failure raised while an order was being submitted.
 *
 * A transport failure says nothing about what the gateway did — an OS suspension dropping the
 * connection mid-flight looks exactly like never reaching it. Reporting a failure there is the one way
 * this SDK could make a host conclude "declined" on a payment that was captured, so the outcome is
 * reported as indeterminate and its recovery entry stays. Anything else — a refusal, a validation
 * error, an unusable response — is an answer, and stays one.
 */
@Throws(HiPayException::class)
public fun indeterminateOrRethrow(failure: HiPayException): Transaction {
    if (failure.code != HiPayErrorCode.NETWORK) throw failure
    return Transaction.verificationPending(null)
}

/**
 * [indeterminateOrRethrow] for an `Authorization` order: a 5xx or an unreadable answer may hide an
 * order as much as a lost one, so it is indeterminate too. Only a refusal proves no order, see
 * [provesNoAuthorizationOrder].
 */
@HiPayInternalApi
@Throws(HiPayException::class)
public fun indeterminateAuthorizationOrRethrow(failure: HiPayException): Transaction {
    if (failure.code != HiPayErrorCode.NETWORK && failure.code != HiPayErrorCode.SERVER) throw failure
    return Transaction.verificationPending(null)
}

/**
 * Whether a failed `Authorization` order proves that no order exists: a refusal does, except the
 * gateway's refusal of a reused order id, which names an earlier order to keep following.
 */
@HiPayInternalApi
public fun provesNoAuthorizationOrder(failure: HiPayException): Boolean =
    failure.code != HiPayErrorCode.NETWORK && failure.code != HiPayErrorCode.SERVER &&
        !isOrderIdAlreadyUsed(failure.apiCode)

/** Whether [apiCode] is the gateway refusing a reused order id ("already paid"): the earlier order exists. */
@HiPayInternalApi
public fun isOrderIdAlreadyUsed(apiCode: Int?): Boolean = apiCode == API_CODE_ORDER_ALREADY_PAID

// Stage-measured: a second order with a used order id answers HTTP 400 with this code.
private const val API_CODE_ORDER_ALREADY_PAID = 3010004

/** The refusal of a second payment while one is in flight on the same controller: no order is placed. */
@HiPayInternalApi
public fun paymentAlreadyInFlight(): HiPayException =
    HiPayException(HiPayErrorCode.VALIDATION, "A payment is already in flight on this controller")

/** The refusal to read an order that was sent but could not be recorded: no read is made. */
@HiPayInternalApi
public fun authorizationNotRecorded(): HiPayException =
    HiPayException(HiPayErrorCode.VALIDATION, "No recovery entry was recorded for this order")
