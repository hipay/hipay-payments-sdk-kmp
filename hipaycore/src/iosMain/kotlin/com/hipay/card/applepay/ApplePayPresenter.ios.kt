// PCI: com.hipay.card path — NEVER log here (paymentData / token must never be logged).
@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.hipay.card.applepay

import com.hipay.card.recovery.createPendingPaymentStore
import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.core.threeds.defaultThreeDSLauncher
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.PassKit.PKPayment
import platform.PassKit.PKPaymentAuthorizationController
import platform.PassKit.PKPaymentAuthorizationControllerDelegateProtocol
import platform.PassKit.PKPaymentAuthorizationResult
import platform.PassKit.PKPaymentAuthorizationStatus
import platform.PassKit.PKPaymentAuthorizationStatus.PKPaymentAuthorizationStatusFailure
import platform.PassKit.PKPaymentAuthorizationStatus.PKPaymentAuthorizationStatusSuccess
import platform.PassKit.PKPaymentRequest
import platform.darwin.NSObject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Presents the native Apple Pay sheet and runs the payment — ONE implementation both delivery
 * channels (Swift SPM + CMP) call, so sheet behaviour never diverges.
 *
 * Flow: narrow the selectable networks by the merchant restriction, validate the config and the order
 * inputs, build the `PKPaymentRequest` (store name, selectable networks, no contact fields), present
 * the sheet, on biometric authorization capture `paymentData`, run the [WalletCoordinator]
 * (tokenize → order → transaction), complete the sheet and report the outcome.
 *
 * Every outcome the gateway can produce comes back as an [ApplePayPaymentResult] — a closed sheet is
 * [ApplePayPaymentResult.Cancelled] and raises nothing, a refused authorization is
 * [ApplePayPaymentResult.Declined] carrying its transaction. A [HiPayException] is reserved for
 * invalid input and for a gateway the SDK could not reach at all.
 *
 * When the gateway asks for an authentication step-up the sheet is completed FIRST and the challenge is
 * presented after it dismisses: a web challenge cannot appear over the system sheet. Apple's own result
 * type has no "pending" case, so a step-up is completed as a success — the wallet did authorize; it is
 * the gateway that still wants a challenge. Only a decline, an error or a missed deadline complete the
 * sheet as a failure.
 *
 * While a payment is in flight a further call fails immediately without presenting a second sheet, so
 * a double tap cannot create two orders — the guarantee lives here rather than in each host.
 */
@Throws(HiPayException::class, CancellationException::class)
public suspend fun runApplePayPayment(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    resolvedNetworks: List<CardNetwork>,
    order: ApplePayOrder,
): ApplePayPaymentResult = withContext(Dispatchers.Main) {
    // PassKit and UIKit are main-thread only: the controller is built, delegated, presented and
    // dismissed here, and the delegate callbacks arrive on this same thread.
    order.ensureValid()
    val sheet = applePaySheetRequest(
        config = applePayConfig,
        resolvedNetworks = applePayConfig.selectableNetworks(resolvedNetworks),
        amount = order.amount,
        currencyCode = order.currency,
        countryCode = order.countryCode,
    )
    val request = buildPaymentRequest(sheet)
    presentWalletSheet(config, request) { coordinator ->
        NominalAuthorization(
            coordinator = coordinator,
            resolver = coordinator.threeDSResolver(applePayConfig, defaultThreeDSLauncher()),
            applePayConfig = applePayConfig,
            order = order,
        )
    }
}

/**
 * [runApplePayPayment] placing an `Authorization` order your backend captures or cancels with its
 * private credentials: same sheet, 20 s budget, step-up and single-flight guard. The order and the
 * configuration are checked first, then the networks the account and the device can pay with are
 * resolved ([customerCountry] narrows them), so a refused input calls nothing. The order is recorded in
 * the pending-payment store of the account placing it ([hiPayApplePayAccountConfig]) before it is sent,
 * and completed with its outcome, so the recovery API follows it. No token is returned: the wallet
 * token is single-use and the order consumes it.
 */
@Throws(HiPayException::class, CancellationException::class)
public suspend fun authorizeApplePayPayment(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    customerCountry: String? = null,
): HiPayApplePayAuthorization = withContext(Dispatchers.Main) {
    order.ensureValid()
    applePayConfig.ensureValid()
    val resolvedNetworks = availableNetworks(config, applePayConfig, order.currency, customerCountry)
    val sheet = applePaySheetRequest(
        config = applePayConfig,
        resolvedNetworks = applePayConfig.selectableNetworks(resolvedNetworks),
        amount = order.amount,
        currencyCode = order.currency,
        countryCode = order.countryCode,
    )
    val request = buildPaymentRequest(sheet)
    val result = presentWalletSheet(config, request) { coordinator ->
        DeferredCaptureAuthorization(
            coordinator = coordinator,
            resolver = coordinator.threeDSResolver(applePayConfig, defaultThreeDSLauncher()),
            applePayConfig = applePayConfig,
            order = order,
            recovery = WalletRecovery({
                @OptIn(HiPayInternalApi::class)
                createPendingPaymentStore(applePayAccountConfig(config, applePayConfig))
            }),
        )
    }
    HiPayApplePayAuthorization(result)
}

/**
 * Enrols the customer in an Apple Pay subscription and places its first payment, a Sale, from the SDK:
 * presents the sheet with the subscription [terms], gets a reusable token, then places [order].
 * Requires iOS 16; for `simple` plans and `bounded` plans starting now, whose total due today is the
 * regular amount, which [order] must carry.
 *
 * Checks run before the sheet, in order, and a failing one shows and calls nothing: iOS 16, the
 * configuration and the order, the terms, the plan and amount, then whether Apple Pay is available
 * for the account and the device ([customerCountry] narrows that query). Each failure is a
 * [HiPayException] with `VALIDATION`, naming the parameter.
 *
 * @param referenceDate today's date as your backend states it, `YYYY-MM-DD`: the trial end and the date
 *   checks follow it, never the device clock.
 */
@Throws(HiPayException::class, CancellationException::class)
public suspend fun runApplePaySubscription(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    order: ApplePayOrder,
    terms: RecurringTerms,
    referenceDate: String,
    customerCountry: String? = null,
): ApplePaySubscriptionResult = withContext(Dispatchers.Main) {
    val prepared = prepareSubscriptionSheet(
        applePayConfig = applePayConfig,
        order = order,
        terms = terms,
        referenceDate = referenceDate,
        recurringSupported = isRecurringSupported(),
    ) { currency -> availableNetworks(config, applePayConfig, currency, customerCountry) }
    val request = buildPaymentRequest(prepared.sheet, prepared.terms)
    presentWalletSheet(config, request) { coordinator ->
        SubscriptionAuthorization(
            coordinator = coordinator,
            resolver = coordinator.threeDSResolver(applePayConfig, defaultThreeDSLauncher()),
            applePayConfig = applePayConfig,
            order = order,
            terms = prepared.terms,
        )
    }
}

/**
 * Enrols the customer in an Apple Pay subscription without a payment: presents the sheet with the
 * subscription [terms] and returns the reusable token's mandate. Your backend places the first payment
 * with it, right after the enrolment, and every next instalment on the mandate's `paymentProduct`.
 * Requires iOS 16; any plan. The sheet shows the total due today, in [currency].
 *
 * Checks run before the sheet, in order, and a failing one shows and calls nothing: iOS 16, the
 * configuration, [currency] and [countryCode], the terms, then whether Apple Pay is available for the
 * account and the device ([customerCountry] narrows that query). Each failure is a [HiPayException]
 * with `VALIDATION`, naming the parameter.
 *
 * @param referenceDate today's date as your backend states it, `YYYY-MM-DD`: the trial end and the date
 *   checks follow it, never the device clock.
 */
@Throws(HiPayException::class, CancellationException::class)
public suspend fun runApplePaySubscriptionTokenOnly(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    terms: RecurringTerms,
    referenceDate: String,
    currency: String,
    countryCode: String,
    customerCountry: String? = null,
): ApplePaySubscriptionTokenResult = withContext(Dispatchers.Main) {
    val prepared = prepareTokenOnlySheet(
        applePayConfig = applePayConfig,
        terms = terms,
        referenceDate = referenceDate,
        currency = currency,
        countryCode = countryCode,
        recurringSupported = isRecurringSupported(),
    ) { code -> availableNetworks(config, applePayConfig, code, customerCountry) }
    val request = buildPaymentRequest(prepared.sheet, prepared.terms)
    presentWalletSheet(config, request) { coordinator ->
        TokenOnlyAuthorization(coordinator = coordinator, applePayConfig = applePayConfig, terms = prepared.terms)
    }
}

// The networks the account and the device can pay with, as the CMP payment resolves them; none when
// Apple Pay is unavailable, which the sheet's own check then reports.
private suspend fun availableNetworks(
    config: HiPayConfig,
    applePayConfig: HiPayApplePayConfig,
    currency: String,
    customerCountry: String?,
): List<CardNetwork> {
    val eligibility = resolveApplePayEligibility(
        config = config,
        device = defaultApplePayDeviceCapability(),
        currency = currency,
        customerCountry = customerCountry,
        allowedNetworks = applePayConfig.allowedNetworks,
    )
    return if (eligibility.state == ApplePayEligibilityState.AVAILABLE) eligibility.resolvedNetworks else emptyList()
}

/**
 * Presents [request] and runs the [authorization] built for it, one wallet flow at a time: a call
 * while another flow is in flight fails without presenting a second sheet.
 */
private suspend fun <R : Any> presentWalletSheet(
    config: HiPayConfig,
    request: PKPaymentRequest,
    authorization: (WalletCoordinator) -> WalletAuthorization<R>,
): R {
    if (!paymentInFlight.tryBegin()) {
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "An Apple Pay payment is already in progress",
        )
    }
    try {
        val flow = authorization(WalletCoordinator(config))
        // The authorization job must survive a cancellation of THIS coroutine: PassKit owns the sheet
        // and must be answered exactly once, so the job gets its own scope instead of being a child
        // that cancellation would kill mid-order, leaving the sheet spinning forever.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        // Deliberately NOT bounded by a wall clock over the whole interaction. A ceiling here looks
        // prudent and is not: the payer may dwell on the sheet, and an authentication step-up has no
        // bound of its own, so a timeout truncates a payment the gateway may already have captured. The
        // authorization chain has its own budget ([WALLET_PAYMENT_DEADLINE_MS]) and answers with an
        // indeterminate outcome precisely so a possible capture is never reported as a failure — a
        // cancellation here could not do that, because the late outcome arrives on a continuation
        // that is no longer active and would be dropped.
        return suspendCancellableCoroutine { continuation ->
            val delegate = PaymentDelegate(flow, scope, continuation)
            val controller = PKPaymentAuthorizationController(paymentRequest = request)
            controller.delegate = delegate
            delegate.retain(controller)
            // Registered before presenting: a cancellation racing the presentation must still dismiss.
            continuation.invokeOnCancellation { delegate.abandon() }
            controller.presentWithCompletion { presented ->
                if (!presented) delegate.failToPresent()
            }
        }
    } finally {
        // Released on every exit — completion, decline, cancel or failure — so the component is
        // immediately usable for a new payment.
        paymentInFlight.end()
    }
}

/** One wallet flow at a time, per process — the sheet is a single system-modal surface anyway. */
private val paymentInFlight = PaymentInFlightGuard()

/**
 * Owns the delegate while the sheet is up, because `PKPaymentAuthorizationController.delegate` is weak.
 *
 * It used to anchor itself (`selfRef = this`), which holds under ARC but not under Kotlin/Native's
 * TRACING collector — an unreachable cycle is exactly what that reclaims, so the delegate could be
 * collected mid-sheet and PassKit, holding only a weak reference, then delivered nothing at all: no
 * authorization, no `didFinish`, no way for the payer to close the sheet. One reference is enough,
 * paired with [paymentInFlight]: engaged for the sheet's lifetime and released together.
 */
private var activeDelegate: PaymentDelegate<*>? = null

/**
 * `PKPaymentAuthorizationControllerDelegate` bridged to the suspended [continuation], running the
 * flow's [authorization] once the customer authorized. The controller holds its delegate WEAKLY, so
 * the delegate keeps a strong self-reference (via [retain]) until the flow ends — released on EVERY
 * exit path (finish, presentation failure, cancellation), never only on `didFinish`, or the delegate,
 * the controller and the config (which holds the `.p12` password) would be retained for the life of
 * the process.
 */
private class PaymentDelegate<R : Any>(
    private val authorization: WalletAuthorization<R>,
    private val scope: CoroutineScope,
    private val continuation: CancellableContinuation<R>,
) : NSObject(), PKPaymentAuthorizationControllerDelegateProtocol {

    private var controller: PKPaymentAuthorizationController? = null
    private var outcome: R? = null
    private var stepUp: WalletStepUp<R>? = null
    private var failure: Throwable? = null
    private var authorizing = false

    fun retain(controller: PKPaymentAuthorizationController) {
        this.controller = controller
        activeDelegate = this
    }

    /** The sheet never appeared: there is nothing to dismiss and no handler to answer. */
    fun failToPresent() {
        resumeAndRelease(
            HiPayException(
                code = HiPayErrorCode.CLIENT,
                message = "Apple Pay sheet could not be presented",
            ),
        )
    }

    /** The awaiting coroutine was cancelled: dismiss the sheet and drop our references. Note that a
     *  programmatic dismissal does NOT call back into `didFinish`, so the release happens here. */
    fun abandon() {
        controller?.dismissWithCompletion(null)
        release()
    }

    override fun paymentAuthorizationController(
        controller: PKPaymentAuthorizationController,
        didAuthorizePayment: PKPayment,
        handler: (PKPaymentAuthorizationResult?) -> Unit,
    ) {
        // PassKit keeps the sheet usable after a failure result, so a second authorization can
        // arrive: answer it, but never start a second order for the same order id.
        if (authorizing || outcome != null || stepUp != null) {
            handler(result(PKPaymentAuthorizationStatusFailure))
            return
        }
        authorizing = true
        // The opaque wallet payload, as its UTF-8 JSON string (never logged).
        val paymentData = NSString.create(
            data = didAuthorizePayment.token.paymentData,
            encoding = NSUTF8StringEncoding,
        ) as String?
        scope.launch {
            var status = PKPaymentAuthorizationStatusFailure
            try {
                val verdict = authorization.authorize(paymentData)
                outcome = verdict.outcome
                stepUp = verdict.stepUp
                if (verdict.succeeded) status = PKPaymentAuthorizationStatusSuccess
            } catch (e: CancellationException) {
                failure = e
                throw e
            } catch (e: Throwable) {
                // Nothing but a HiPayException may cross the Kotlin/Native boundary — an undeclared
                // exception out of an exported suspend function terminates the host app.
                failure = e as? HiPayException ?: HiPayException(
                    code = HiPayErrorCode.CLIENT,
                    message = "Apple Pay payment failed",
                    cause = e,
                )
            } finally {
                // PassKit must get exactly one answer, cancellation included, or the sheet never
                // stops spinning and `didFinish` never arrives.
                handler(result(status))
                authorizing = false
            }
        }
    }

    override fun paymentAuthorizationControllerDidFinish(controller: PKPaymentAuthorizationController) {
        val challenged = stepUp
        if (challenged == null) {
            controller.dismissWithCompletion(null)
            resumeAndRelease(null)
            return
        }
        stepUp = null
        // The dismissal is asynchronous, and a challenge cannot be presented while the sheet still owns
        // the anchor window — a session started too early simply refuses to appear. So the challenge
        // waits for the dismissal to complete rather than starting from here.
        controller.dismissWithCompletion {
            scope.launch {
                try {
                    outcome = challenged.resolve()
                } finally {
                    // The awaiting caller must be answered on every path, cancellation included, or the
                    // payment hangs for the life of the process and the component stays blocked.
                    if (outcome == null) outcome = challenged.unresolved()
                    resumeAndRelease(null)
                }
            }
        }
    }

    private fun resumeAndRelease(presentationFailure: Throwable?) {
        if (continuation.isActive) {
            val settled = outcome
            val error = presentationFailure ?: failure
            when {
                // A settled outcome wins over a later failure: if the customer was charged, reporting
                // that payment as failed would be worse than any follow-up error.
                settled != null -> continuation.resume(settled)
                error != null -> continuation.resumeWithException(error)
                // The sheet went away while the flow was still running: the flow decides what that means.
                authorizing -> try {
                    continuation.resume(authorization.interrupted())
                } catch (e: HiPayException) {
                    continuation.resumeWithException(e)
                }
                // Nothing was ever authorized → the customer dismissed the sheet. Not an error.
                else -> continuation.resume(authorization.cancelled())
            }
        }
        release()
    }

    private fun release() {
        controller = null
        if (activeDelegate === this) activeDelegate = null
    }

    private fun result(status: PKPaymentAuthorizationStatus) =
        PKPaymentAuthorizationResult(status = status, errors = null)
}
