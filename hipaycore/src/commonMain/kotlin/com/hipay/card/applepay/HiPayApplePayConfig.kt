// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlin.coroutines.cancellation.CancellationException

/**
 * The merchant's Apple Pay settings, passed alongside the card [com.hipay.core.HiPayConfig]. A merchant
 * not using Apple Pay provides none of this.
 *
 * @property merchantIdentifier the Apple Pay merchant id, listed in the app's Apple Pay entitlement.
 * @property privateKeyPassword the `.p12` merchant certificate password; injected at runtime, never
 *   shipped in the binary nor logged.
 * @property merchantDisplayName the store name shown on the sheet's total line (not HiPay).
 * @property applePayUsername an optional dedicated Apple Pay account; when set, tokenization and order
 *   both use it. Blank counts as absent.
 * @property allowedNetworks an optional restriction of the networks offered; empty accepts all the
 *   account routes.
 */
public class HiPayApplePayConfig(
    public val merchantIdentifier: String,
    public val privateKeyPassword: String,
    public val merchantDisplayName: String,
    public val applePayUsername: String? = null,
    public val allowedNetworks: List<CardNetwork> = emptyList(),
) {
    // No validation here: a throwing constructor would crash the Swift host. [ensureValid] runs before
    // any sheet opens.

    // Never expose the .p12 password.
    override fun toString(): String =
        "HiPayApplePayConfig(merchantIdentifier=$merchantIdentifier, merchantDisplayName=$merchantDisplayName, " +
            "privateKeyPassword=***, applePayUsername=$applePayUsername, allowedNetworks=$allowedNetworks)"
}

/**
 * Checks the mandatory Apple Pay fields; the payment entry points call it too. Call it early to fail
 * at startup rather than at the first payment.
 *
 * @throws HiPayException `VALIDATION`, naming the first blank field.
 */
@Throws(HiPayException::class, CancellationException::class)
public fun HiPayApplePayConfig.ensureValid() {
    fun require(value: String, field: String) {
        if (value.isBlank()) {
            throw HiPayException(
                code = HiPayErrorCode.VALIDATION,
                message = "Apple Pay configuration: $field is required",
            )
        }
    }
    require(merchantIdentifier, "merchantIdentifier")
    require(privateKeyPassword, "privateKeyPassword")
    require(merchantDisplayName, "merchantDisplayName")
}

// The networks the sheet offers: the account's routable ones, narrowed by [allowedNetworks] when set.
internal fun HiPayApplePayConfig.selectableNetworks(resolvedNetworks: List<CardNetwork>): List<CardNetwork> =
    if (allowedNetworks.isEmpty()) resolvedNetworks else resolvedNetworks.filter { it in allowedNetworks }

/**
 * The account Apple Pay orders are placed with, to follow Apple Pay authorizations through the
 * recovery API: `rememberHiPayPaymentRecovery(hiPayApplePayAccountConfig(config, applePayConfig))`.
 *
 * @param config the card account configuration.
 * @param applePayConfig the Apple Pay settings.
 * @return the dedicated Apple Pay account when [HiPayApplePayConfig.applePayUsername] is set (with the
 *   card account password), else [config]. Each call builds a new value: keep the result.
 */
public fun hiPayApplePayAccountConfig(config: HiPayConfig, applePayConfig: HiPayApplePayConfig): HiPayConfig =
    applePayAccountConfig(config, applePayConfig)

// A blank username counts as absent: authenticating as ":password" would only get a 401.
internal fun applePayAccountConfig(config: HiPayConfig, applePayConfig: HiPayApplePayConfig): HiPayConfig =
    applePayConfig.applePayUsername
        ?.takeIf { it.isNotBlank() }
        ?.let { HiPayConfig(it, config.password, config.environment, config.settings) }
        ?: config
