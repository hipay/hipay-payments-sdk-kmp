// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.applepay

import com.hipay.core.gateway.model.Transaction
import com.hipay.core.monitoring.HiPayInternalApi

/**
 * Builds the Apple Pay results the Swift facade maps, whose constructors are internal: its tests drive
 * that mapping with them, without PassKit.
 */
@HiPayInternalApi
public object ApplePayPaymentResults {
    public fun completed(transaction: Transaction): ApplePayPaymentResult = ApplePayPaymentResult.Completed(transaction)
    public fun declined(transaction: Transaction): ApplePayPaymentResult = ApplePayPaymentResult.Declined(transaction)
    public fun pending(transaction: Transaction, orderId: String?): ApplePayPaymentResult =
        ApplePayPaymentResult.Pending(transaction, orderId)
    public fun notCompleted(transaction: Transaction): ApplePayPaymentResult = ApplePayPaymentResult.NotCompleted(transaction)
    public fun cancelled(): ApplePayPaymentResult = ApplePayPaymentResult.Cancelled
}
