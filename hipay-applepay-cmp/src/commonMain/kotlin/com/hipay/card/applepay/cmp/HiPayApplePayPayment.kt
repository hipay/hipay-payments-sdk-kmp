package com.hipay.card.applepay.cmp

import com.hipay.card.applepay.ApplePayEligibilityResult
import com.hipay.card.applepay.ApplePayOrder
import com.hipay.card.applepay.ApplePayPaymentResult
import com.hipay.card.applepay.ApplePaySubscriptionResult
import com.hipay.card.applepay.ApplePaySubscriptionTokenResult
import com.hipay.card.applepay.HiPayApplePayAuthorization
import com.hipay.card.applepay.HiPayApplePayConfig
import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs an Apple Pay payment from a Compose-Multiplatform host: presents the sheet, tokenizes the
 * wallet token, creates the order and reports the outcome.
 *
 * This is a thin delegation to the ONE shared implementation the Swift SPM channel also calls, so the
 * sheet behaves identically on both — nothing about the flow is reimplemented here.
 *
 * Apple Pay is iOS-only: on Android this always throws [UnsupportedOperationException] rather than
 * pretending, so a host that forgets to gate on [hiPayApplePaySupported] gets a clear message instead
 * of silence.
 */
@Throws(HiPayException::class, CancellationException::class)
public expect suspend fun runHiPayApplePayPayment(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    customerCountry: String? = null,
): ApplePayPaymentResult

/**
 * [runHiPayApplePayPayment] placing an `Authorization` order your backend captures or cancels with its
 * private credentials. [ApplePayPaymentResult.Completed] means the gateway finished the order: read the
 * transaction `status` (`116` = authorized). No token is returned: the wallet token is single-use.
 * The order is recorded in the pending-payment store of the account that placed it; follow it with
 * `rememberHiPayPaymentRecovery(hiPayApplePayAccountConfig(config, applePayConfig))` (`hipaycard-cmp`).
 * On Android this always throws [UnsupportedOperationException].
 */
@Throws(HiPayException::class, CancellationException::class)
public expect suspend fun authorizeHiPayApplePayPayment(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    customerCountry: String? = null,
): HiPayApplePayAuthorization

/**
 * Enrols the customer in an Apple Pay subscription and places its first payment, a Sale, from a
 * Compose-Multiplatform host: the sheet shows the subscription [terms], then the SDK gets a reusable
 * token and places [order]. For `simple` plans and `bounded` plans starting now; [order] carries the
 * total due today. Requires iOS 16: on iOS 15 it throws [HiPayException] « requires iOS 16 ».
 *
 * A thin delegation to the shared implementation, which checks everything before the sheet and resolves
 * the availability itself. On Android this always throws [UnsupportedOperationException].
 *
 * @param referenceDate today's date as your backend states it, `YYYY-MM-DD`; never the device clock.
 */
@Throws(HiPayException::class, CancellationException::class)
public expect suspend fun runApplePaySubscription(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    terms: RecurringTerms,
    referenceDate: String,
    customerCountry: String? = null,
): ApplePaySubscriptionResult

/**
 * Enrols the customer in an Apple Pay subscription without a payment, from a Compose-Multiplatform
 * host: the sheet shows the subscription [terms] and the total due today in [currency], and the result
 * carries the mandate your backend places the first payment with. Any plan. Requires iOS 16: on iOS 15
 * it throws [HiPayException] « requires iOS 16 ». On Android this always throws
 * [UnsupportedOperationException].
 *
 * @param referenceDate today's date as your backend states it, `YYYY-MM-DD`; never the device clock.
 */
@Throws(HiPayException::class, CancellationException::class)
public expect suspend fun runApplePaySubscriptionTokenOnly(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    terms: RecurringTerms,
    referenceDate: String,
    currency: String,
    countryCode: String,
    customerCountry: String? = null,
): ApplePaySubscriptionTokenResult

/**
 * Whether Apple Pay can be offered, and why — drives the button's visibility, and lets a host explain
 * an absent button instead of leaving it a mystery.
 *
 * Combines the device's capability with the networks the account accepts. Note Amex is never routable
 * via Apple Pay at HiPay, so a wallet holding only an Amex card resolves to unavailable.
 */
@Throws(HiPayException::class, CancellationException::class)
public expect suspend fun resolveHiPayApplePayAvailability(
    config: HiPayConfig,
    currency: String,
    customerCountry: String? = null,
    allowedNetworks: List<CardNetwork> = emptyList(),
): ApplePayEligibilityResult

/** Whether this platform can do Apple Pay at all — false on Android, true on iOS. */
public expect fun hiPayApplePaySupported(): Boolean
