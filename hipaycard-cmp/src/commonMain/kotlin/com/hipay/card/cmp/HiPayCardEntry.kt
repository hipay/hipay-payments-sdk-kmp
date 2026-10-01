package com.hipay.card.cmp

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.hipay.card.authorization.HiPayAuthorization
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.HiPayPendingPayment
import com.hipay.card.store.DEFAULT_SAVED_CARDS_DISPLAY_COUNT
import com.hipay.card.store.SavedCard
import com.hipay.card.style.HiPayCardEntryStyle
import com.hipay.card.store.SavedCardOutcome
import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.CustomerInfo
import com.hipay.card.PaymentPhase
import com.hipay.core.gateway.model.OrderOptions
import com.hipay.core.gateway.model.Transaction
import kotlinx.coroutines.flow.StateFlow

/**
 * CMP card-entry controller (Epic 10) — the shared, Compose-Multiplatform contract a
 * CMP merchant drives from `commonMain`. Mirrors the native `:hipaycard`
 * `HiPayCardEntryController`: the host renders its own pay button and calls [pay];
 * the card token stays internal and the host receives only a [Transaction]
 * (PAN never leaves the component — PCI boundary).
 *
 * Design (i): the Android actual delegates to `:hipaycard`; the iOS actual renders in
 * Compose-MP (placeholder until story 10.2). Types are all from the shared core.
 */
expect class HiPayCardController(
    config: HiPayConfig,
    allowedNetworks: List<CardNetwork> = emptyList(),
    /** Explicit integrator opt-in for the one-click (saved cards) UI — off by default: without it
     *  the component renders and behaves exactly as before and no card store is ever created. */
    oneClickEnabled: Boolean = false,
    /** How many saved cards the one-click UI shows before a "Show more" control. Clamped 1..10;
     *  bounds the DISPLAY only — every saved card is still persisted. */
    savedCardsDisplayCount: Int = DEFAULT_SAVED_CARDS_DISPLAY_COUNT,
    /** Ask the payer to confirm before a saved card is deleted. OFF by default: reaching the trash
     *  already takes two deliberate steps (left-swipe or long-press, then tapping the trash), so a
     *  dialog on top adds friction rather than intent. The confirmation is shown REGARDLESS of this
     *  flag when the request comes from the screen-reader "Delete" action, which is a single step
     *  with no trash to aim at. */
    confirmCardDeletion: Boolean = false,
    /** Currency the account's accepted card products are resolved for — a contract can differ per
     *  currency, so this should match the currency the order will be created in. */
    currency: String = "EUR",
) {
    /** True when every required field is valid, or a saved card is selected (Compose-observable). */
    val canPay: Boolean

    /** Where the running payment is, for a host progress indicator; null when idle. Read-only. */
    val paymentPhase: PaymentPhase?

    /** The saved cards offered for one-click, most recent first; empty when none or not loaded. */
    val savedCards: List<SavedCard>

    /** The active selection: a saved card, or null = the new-card branch (fields expanded). */
    val selectedSavedCard: SavedCard?

    /** The in-frame "save this card" switch state (consent) — default OFF, reset after each save. */
    val saveCardOptIn: Boolean

    /** Select [card] (collapses the entry fields — their values are preserved). Ignored when the
     *  card is not one of [savedCards]. */
    fun selectSavedCard(card: SavedCard)

    /** Select the new-card branch (expands the entry fields). */
    fun selectNewCard()

    /** False until the first saved-cards load has settled. */
    val savedCardsLoaded: Boolean

    /** True while [collapseNewCard] has a card to go back to. */
    val canCollapseNewCard: Boolean

    /** Puts back the card shown before [selectNewCard], hiding the entry fields. Typed values are
     *  hidden, not cleared. Falls back to the most recent card if the remembered one is gone. */
    fun collapseNewCard()

    /** Save-switch handler. */
    fun onSaveCardOptInChange(optIn: Boolean)

    /** (Re)loads [savedCards] and resets the selection (no-op unless one-click opted in). */
    suspend fun refreshSavedCards()

    /** Deletes [card] from the store then refreshes (a deleted selected card falls to the new-card
     *  branch; the last card yields the no-card state). No-op unless one-click opted in. */
    suspend fun deleteSavedCard(card: SavedCard)

    /** True while a [pay] is in flight (set by the SDK, story 11.14); the card UI locks its fields
     *  on this and the host disables its Pay button with `!canPay || isProcessing`. */
    val isProcessing: Boolean

    /**
     * Tokenizes the entered card and creates the order. On a `FORWARDING` outcome the SDK presents
     * the 3DS challenge itself and returns the FINAL, server-confirmed [Transaction] (FR9). The
     * [threeDS] mode (iOS): [HiPayThreeDSMode.IN_APP_SESSION] (default) = in-app
     * `ASWebAuthenticationSession` (self-captures the callback, no host wiring);
     * [HiPayThreeDSMode.EXTERNAL_BROWSER] = external Safari (host forwards the return via
     * [resume3DS]). On Android both modes use Chrome Custom Tabs + [resume3DS] from `onNewIntent`.
     * [options] carries the optional gateway parameters for this order — see [OrderOptions].
     */
    suspend fun pay(
        orderId: String,
        amount: String,
        currency: String = "EUR",
        description: String,
        language: String = "en_GB",
        redirectScheme: String,
        authenticationIndicator: Int = 0,
        signature: String? = null,
        customer: CustomerInfo? = null,
        shipping: CustomerInfo? = null,
        threeDS: HiPayThreeDSMode = HiPayThreeDSMode.IN_APP_SESSION,
        saveCard: Boolean = false,
        options: OrderOptions? = null,
    ): Transaction

    /**
     * One-click payment with a previously saved card: the order is created directly from the
     * stored reusable token — no card re-entry, no CVV, no tokenization round-trip. 3DS behaves
     * exactly as in [pay]. On a final `COMPLETED` the card's recency is bumped. If the gateway
     * reports the stored token as no longer usable, the card is purged from local storage and a
     * `HiPayException` with `HiPayErrorCode.CARD_NO_LONGER_VALID` is thrown — fall back to card
     * entry. A declined payment is returned as a normal `DECLINED` transaction.
     *
     * Android: requires the card component rendered (it binds the presentation context) or an
     * explicitly bound context; fails fast with `IllegalStateException` otherwise.
     * [options] carries the optional gateway parameters for this order — see [OrderOptions].
     */
    suspend fun payWithSavedCard(
        card: SavedCard,
        orderId: String,
        amount: String,
        currency: String = "EUR",
        description: String,
        language: String = "en_GB",
        redirectScheme: String,
        authenticationIndicator: Int = 0,
        signature: String? = null,
        customer: CustomerInfo? = null,
        shipping: CustomerInfo? = null,
        threeDS: HiPayThreeDSMode = HiPayThreeDSMode.IN_APP_SESSION,
        options: OrderOptions? = null,
    ): Transaction

    /**
     * Places an `Authorization` order instead of a sale, for a backend that captures or cancels it
     * itself. Same routing, 3DS and card handling as [pay], one-click included (the token is then the
     * stored multi-use one). Returns the token, in memory only, the `transactionReference` (null when
     * the response was lost: reconcile by [orderId]) and the final [Transaction]. The order is then
     * followed in [authorizations] while [HiPayCardEntry] is on screen.
     */
    @HiPayExperimentalApi
    suspend fun authorize(
        orderId: String,
        amount: String,
        currency: String = "EUR",
        description: String,
        language: String = "en_GB",
        redirectScheme: String,
        authenticationIndicator: Int = 0,
        signature: String? = null,
        customer: CustomerInfo? = null,
        shipping: CustomerInfo? = null,
        threeDS: HiPayThreeDSMode = HiPayThreeDSMode.IN_APP_SESSION,
        saveCard: Boolean = false,
        options: OrderOptions? = null,
    ): HiPayAuthorization

    /**
     * Places the `Authorization` order from an existing [token], e.g. one from [tokenize]: same 3DS and
     * follow-up as the other [authorize], without touching the card fields or a selected saved card.
     * The payment product comes from the token's brand (unknown: `HiPayException(VALIDATION)`, no
     * order) and a multi-use token declares the order one-click. The returned
     * [HiPayAuthorization.token] is `token.token`.
     */
    @HiPayExperimentalApi
    suspend fun authorize(
        token: CardToken,
        orderId: String,
        amount: String,
        currency: String = "EUR",
        description: String,
        language: String = "en_GB",
        redirectScheme: String,
        authenticationIndicator: Int = 0,
        signature: String? = null,
        customer: CustomerInfo? = null,
        shipping: CustomerInfo? = null,
        threeDS: HiPayThreeDSMode = HiPayThreeDSMode.IN_APP_SESSION,
        options: OrderOptions? = null,
    ): HiPayAuthorization

    /**
     * Tokenizes the entered card and returns the token, with no order. **No 3DS runs here**: an order
     * your backend places from this token authenticates nothing. With a saved card selected, returns
     * its stored token without a network call, and [multiUse] is ignored. The CVV is cleared.
     */
    @HiPayExperimentalApi
    suspend fun tokenize(multiUse: Boolean = false): CardToken

    /**
     * The authorizations this controller placed, newest first. Polled while [HiPayCardEntry] is on
     * screen, for ten minutes at most, until captured, cancelled or acknowledged.
     */
    @HiPayExperimentalApi
    val authorizations: StateFlow<List<HiPayPendingPayment>>

    /** Follows [authorizations] until cancelled; [HiPayCardEntry] calls it while on screen. Single-flight. */
    @HiPayExperimentalApi
    suspend fun pollAuthorizations()

    /**
     * Acknowledges [orderId] in the recovery store and drops it from [authorizations] at once. Returns
     * whether a store entry was removed. After a process restart, use `HiPayPaymentRecovery` instead.
     */
    @HiPayExperimentalApi
    suspend fun acknowledge(orderId: String): Boolean

    /**
     * Reads [orderId] from the gateway now, with the signature of its `authorize()` call, and updates
     * [authorizations] at once. Null for an order this controller did not authorize, or whose entry is
     * gone. Throws on a refused or failed read, as `refreshPayment` does.
     */
    @HiPayExperimentalApi
    suspend fun refresh(orderId: String): HiPayPendingPayment?

    /**
     * Result of the most recent `pay(saveCard = true)` save attempt (observable), for the host to
     * react to (e.g. a "card saved" / "card not saved" notice). Null when no save was attempted.
     */
    val lastSaveOutcome: SavedCardOutcome?

    /**
     * Forward the 3DS deep-link return here (Android: from the host Activity's `onNewIntent`) so the
     * SDK confirms + resumes the suspended [pay]. No-op on iOS (the in-app session self-captures) and
     * when no 3DS is pending. Story 11.13.
     */
    fun resume3DS(url: String)

    /** Releases the controller's resources (owned coroutine scope). */
    fun dispose()
}

/**
 * Shared card-entry composable. Call from your CMP `commonMain`.
 *
 * Scrolling is the HOST's job: this never scrolls itself. With one-click enabled the payer can reveal
 * every stored card at once ("Show more"), so place it inside a `verticalScroll` container or the
 * controls below the list can end up unreachable.
 *
 * @param localeOverride optional ISO language ("fr"/"en"/"it"); null → device locale. An
 * unsupported language (anything else, e.g. "de") falls back to English — not to the device
 * locale. Note: before 0.3.0 the iOS target ignored this and always rendered English — from
 * 0.3.0 the component follows the device locale (or this override) on both targets, like the
 * native Android/iOS components.
 * @param style visual customization (colors, typography, field metrics); defaults to the SDK
 * look ([HiPayCardEntryStyle.hipayDefault]). Applied by the shared renderer on the iOS target
 * and, on the Android target, by the native Android component this delegates to — the same
 * style values render the same look on both. @since 0.3.0
 */
@Composable
expect fun HiPayCardEntry(
    controller: HiPayCardController,
    modifier: Modifier = Modifier,
    setsAccessibilityOrder: Boolean = true,
    localeOverride: String? = null,
    style: HiPayCardEntryStyle = HiPayCardEntryStyle.hipayDefault,
)
