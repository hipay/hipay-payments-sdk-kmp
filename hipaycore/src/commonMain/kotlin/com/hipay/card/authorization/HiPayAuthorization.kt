// PCI: com.hipay.card path — NEVER log here.
package com.hipay.card.authorization

import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.Transaction

/**
 * What `authorize()` hands back: an `Authorization` order, placed with 3DS handled by the SDK, that
 * the host's backend captures or cancels itself.
 *
 * [token] lives in memory only: the SDK never persists it. [transactionReference] is null when the
 * order's response was lost; reconcile by your own order id then. [transaction] is the final state,
 * `completed` with status `116` once authorized.
 */
@HiPayExperimentalApi
public class HiPayAuthorization(
    public val token: String,
    public val transactionReference: String?,
    public val transaction: Transaction,
) {
    override fun toString(): String =
        "HiPayAuthorization(token=<redacted>, transactionReference=$transactionReference, " +
            "state=${transaction.state}, status=${transaction.status})"
}
