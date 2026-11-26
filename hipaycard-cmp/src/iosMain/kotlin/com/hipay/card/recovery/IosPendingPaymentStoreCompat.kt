// PCI: com.hipay.card path — never log here.
package com.hipay.card.recovery

import com.hipay.core.HiPayConfig
import com.hipay.core.monitoring.HiPayInternalApi

/**
 * Opens the Keychain-backed pending-payment store of [config]'s account.
 *
 * @param config the account whose payments the store holds.
 * @param pendingTtlMillis how long an unresolved payment is kept.
 * @param resolvedTtlMillis how long a resolved payment is kept.
 * @return the store.
 */
@Deprecated(
    "Follow payments through the recovery API instead",
    ReplaceWith("rememberHiPayPaymentRecovery(config)", "com.hipay.card.cmp.rememberHiPayPaymentRecovery"),
)
@OptIn(HiPayInternalApi::class)
public fun createPendingPaymentStore(
    config: HiPayConfig,
    pendingTtlMillis: Long = DEFAULT_PENDING_PAYMENT_TTL_MILLIS,
    resolvedTtlMillis: Long = DEFAULT_RESOLVED_PAYMENT_TTL_MILLIS,
): PendingPaymentStore = openPendingPaymentStore(config, pendingTtlMillis, resolvedTtlMillis)
