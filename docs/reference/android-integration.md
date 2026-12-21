# Android integration

This page shows how to render the card component, run a payment and handle 3DS, saved cards and interrupted payments on Android.

## Use the component

```kotlin
import com.hipay.core.HiPayConfig
import com.hipay.core.Environment
import com.hipay.card.HiPayCardEntry
import com.hipay.card.HiPayCardEntryController

val config = HiPayConfig(username = "…", password = "…", environment = Environment.STAGE)
val controller = HiPayCardEntryController(config, allowedNetworks = emptyList())

setContent { HiPayCardEntry(controller) }   // or host in an XML/Fragment via ComposeView
```

Pay (suspend; the card token never leaves the controller):

```kotlin
// HS signature computed by your backend. For a first stage test, see Testing on stage.
val signature = signatureFromYourBackend(orderId, amount = "10.00", currency = "EUR")
val tx = controller.pay(
    orderId = orderId, amount = "10.00", currency = "EUR",
    description = "Order …", redirectScheme = "yourscheme",
    authenticationIndicator = 0,            // 0 bypass / 1 if-available / 2 mandatory 3DS
    signature = signature,
    // autoPresent3DS = true is the default, see "3DS presentation" below
)
when (tx.state) {                           // tx is the FINAL state (3DS already handled)
    TransactionState.COMPLETED -> { /* success */ }
    TransactionState.PENDING -> { /* pending */ }
    TransactionState.DECLINED -> { /* declined */ }
    else -> { /* ERROR (FORWARDING only if you set autoPresent3DS = false) */ }
}
```

To compute a signature locally for a first test, see [Testing on stage](stage-testing.md).

The order `amount` carries exactly the decimals of its currency (ISO 4217): `"10.00"` in EUR (not
`"10"`), `"1200"` in JPY, `"12.345"` in TND. Any other form fails with a validation error before the
order is sent. Your backend signs it as described in [Order signature](order-signature.md).

!!! note "The card fields lock during payment"
    While `pay()` is in flight, the SDK exposes `controller.isProcessing` and `HiPayCardEntry`
    disables its fields on it, with no parameter to wire. Disable your own Pay button the same way:
    `enabled = controller.canPay && !controller.isProcessing`.
    After a successful order the SDK also clears the card (PCI), so `canPay` is false. A new payment
    needs a fresh card entry.

## Payment progress

`controller.paymentPhase` reports which step the payment is on (`TOKENIZING`, `CREATING_ORDER`,
`AUTHENTICATING`, `CONFIRMING`) and is `null` when idle. It is read-only and observable from Compose,
so you can replace a generic spinner with your own wording:

```kotlin
controller.paymentPhase?.let { phase -> Text(myLabelFor(phase)) }
```

The payer-facing wording is yours: the SDK ships no localized strings for these phases.

## Optional gateway parameters

`pay(...)` and `payWithSavedCard(...)` send what the SDK models. For any other parameter the gateway
accepts, such as a per-order notification URL, a bank-statement descriptor or the basket, pass an
`OrderOptions`:

```kotlin
val options = OrderOptions.Builder()
    .notifyUrl("https://your-backend.example/hipay/notify")   // overrides the back-office URL
    .softDescriptor("MY SHOP")                                // shown on the payer's statement
    .customData("internal_reference", "ORD-987465")           // your own data, shown in the back office
    .custom("shipping", "1.00")                               // a gateway parameter the SDK does not model
    .build()

val tx = controller.pay(/* … */, options = options)
```

`build()` throws `HiPayException` with `HiPayErrorCode.VALIDATION` if a value is rejected, so an
invalid `notifyUrl` fails before any order is created rather than at the gateway.

`customData(...)` and `custom(...)` are not interchangeable. Your own data goes through
`customData(...)`, which fills the gateway's `custom_data`. The order schema accepts no arbitrary
top-level parameter, so the gateway refuses an invented name passed to `custom(...)`.

`custom(...)` refuses the fields the SDK owns: the signature-covered ones (`orderid`, `amount`,
`currency`), the card token, the return URLs, and the customer/shipping blocks, which have typed
parameters. `OrderOptions.RESERVED_FIELDS` is the full list.

PSD2 / 3DS2 data the SDK does not model, such as `merchant_risk_statement`, `previous_auth_info` or `account_info`, can be sent with `custom(...)` under their gateway names. See the [HiPay Order API reference](https://docs.hipay.com/references/api/online-payments/order) for their content.

!!! warning "`notifyUrl` is not covered by the order signature"
    `notifyUrl` overrides your account configuration and is **not covered by the order signature**,
    so a tampered build of your app could point the notification elsewhere. Notifications remain
    signed, so nothing can be forged in your name, but yours can be suppressed, leaving a
    reconciliation gap. Prefer the back-office setting in production.

## One-click payments

A returning payer pays with a card saved on a previous purchase, with no card number and no security
code. One-click is **off by default**: nothing is stored and no card store is created until you
enable it.

```kotlin
val controller = HiPayCardEntryController(
    config,
    oneClickEnabled = true,
    // Optional (default 3, clamped 1..10): how many cards show before "Show more".
    savedCardsDisplayCount = 3,
)
```

**Place the component in a scrollable container.** `HiPayCardEntry` renders a plain `Column` and
never scrolls on its own. With one-click enabled, the payer can reveal every stored card at once with
"Show more" (up to 20 are kept), so the component can grow taller than the screen. Put it inside a
`verticalScroll` container, otherwise "Show less", "New card" and your own Pay button can end up
off-screen and unreachable:

```kotlin
Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
    HiPayCardEntry(controller)
    // your Pay button
}
```

Offer to save the card on a successful payment. The component asks the payer for consent:

```kotlin
val tx = controller.pay(/* … */, saveCard = true)
controller.lastSaveOutcome   // SAVED / NOT_ELIGIBLE / STORAGE_FAILED
```

**Paying with a saved card needs no new call.** When the payer selects one, your existing `pay(...)`
uses the stored token, so your Pay button stays the single entry point:

```kotlin
controller.savedCards          // List<SavedCard>: maskedPan, network, holder, expiry
controller.selectSavedCard(card)
controller.selectNewCard()     // back to card entry
controller.deleteSavedCard(card)
controller.refreshSavedCards()
```

`payWithSavedCard(...)` exists for headless hosts that drive the choice themselves.

**How the payer deletes a card.** A left swipe or a long press on a row reveals a delete button.
Tapping it deletes the card; swiping the row back cancels. Since this takes two deliberate steps,
there is no confirmation dialog by default. Pass `confirmCardDeletion = true` if your checkout needs
one:

```kotlin
val controller = HiPayCardEntryController(
    config,
    oneClickEnabled = true,
    confirmCardDeletion = true,   // optional; off by default
)
```

The dialog is always shown when the deletion comes from the screen-reader "Delete card" action,
because that path is a single step with no swipe to undo it.

The saved-card list is filtered by the same account rules as a new entry: a stored card on a
network your account no longer accepts is removed from the list.

Only a **token** is stored, never the card number or the security code. On Android the token is
AES/GCM-encrypted with a non-exportable Keystore key and kept in the SDK's DataStore file.

!!! tip "Recommended hardening"
    Exclude `datastore/hipay_saved_cards.preferences_pb` from backup in your app's
    `dataExtractionRules` / `fullBackupContent`, so a device transfer cannot carry an undecryptable
    blob.

!!! warning "`CARD_NO_LONGER_VALID`"
    A stored token can stop being accepted: the card expired, was replaced, or the issuer revoked
    it. The payment then fails with `HiPayErrorCode.CARD_NO_LONGER_VALID`, the card is removed from
    the list, and the payer must enter a card again. Handle this case explicitly: it is the one
    one-click failure that is not worth retrying.

## 3DS presentation

3DS presentation is turnkey and on by default. `pay(...)` **presents the 3DS challenge in Chrome
Custom Tabs** and returns the **final**, server-confirmed transaction: you do not open a browser or
call `getTransaction`. Custom Tabs returns through your app's URL scheme, so the one piece of host
wiring is to forward the deep-link return once to `resume3DS(...)`.

```xml
<!-- AndroidManifest.xml: host activity, launchMode="singleTop" -->
<intent-filter>
    <action android:name="android.intent.action.VIEW" />
    <category android:name="android.intent.category.DEFAULT" />
    <category android:name="android.intent.category.BROWSABLE" />
    <data android:scheme="yourscheme" android:host="hipay-payments" />
</intent-filter>
```

```kotlin
override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    intent.data?.let { controller.resume3DS(it.toString()) }   // SDK confirms + resumes pay()
}
```

`pay()` suspends across the challenge and returns the final transaction. The outcome is always
confirmed with the server through `getTransaction`; redirect parameters are never trusted. Pass
`autoPresent3DS = false` to get the raw `FORWARDING` transaction and handle the redirect yourself.
See [Manual 3DS confirmation](android-advanced-integration.md#manual-3ds-confirmation).

!!! note "Dismissed challenge"
    If the user closes the Custom Tab without finishing, the SDK never assumes an abort. It checks
    with the server: a payment that actually completed comes back `COMPLETED`, a genuine abort stays
    `FORWARDING`. If the server is **unreachable** during that check, `pay()` returns an
    indeterminate **`PENDING`** ("verification required") rather than a false abort or a thrown
    exception. Query `getTransaction` later to resolve it.

!!! warning "A lost connection returns `PENDING`, not a failure"
    If the connection drops while the order is in flight (for example, an OS suspension during a long
    time in the background), the SDK cannot know whether the gateway took the payment, so `pay()`
    returns **`PENDING`** instead of throwing. Treat it as "to be verified", never as a failure: the
    payment may have been captured. It stays listed by the recovery API below.

## Interrupted payments

A payment can be interrupted in ways a callback cannot survive: the OS suspends your app during a 3DS
challenge and drops the connection, or the process is killed. The SDK records each payment it
starts, keyed on **your own order id**, so you can recover it afterwards.

```kotlin
val recovery = hiPayPaymentRecovery(context, config)          // build it at launch; it is cheap

// Every call suspends: the secure store does blocking I/O, so call them from a coroutine.
for (payment in recovery.unresolvedPayments()) {              // reads the device, not the network
    payment.orderId        // the id YOU passed to pay()
    payment.lastState      // PENDING while nothing final is known
    payment.referenceKnown // false ⇒ the order was never answered

    val refreshed = recovery.refreshPayment(payment.orderId, signature)  // asks the gateway
    recovery.acknowledge(payment.orderId)                     // once you have recorded the outcome
}
```

You never handle a HiPay transaction reference: you query with the id you created, and the SDK keeps
the mapping. Nothing here re-submits an order: the stored entry holds no card token, so it cannot.

**An entry survives its own resolution.** Only `acknowledge(...)` removes it, or the end of its
lifetime: seven days for a payment left unanswered, forty-eight hours once final. Deleting it on
resolution would lose the case this API exists for: an app that stops between learning the outcome
and recording it. At most fifty entries are kept, oldest removed first, so a longer lifetime cannot
grow the cost of the payment path. Both lifetimes are arguments of `hiPayPaymentRecovery(...)`, so
you can shorten them to test the flow.

**Signing the read.** An account that signs its orders refuses an unsigned transaction read with
`401`, so pass the HS signature your backend computed for that order. The snapshot carries the amount
and the currency so the signature can be recomputed from the entry alone.

`refreshPayment` throws when the gateway cannot be reached. This means the question could not be
asked, never that the payment failed. The entry is kept, so retry later.

!!! note "`referenceKnown == false` is still recoverable"
    The HiPay reference only exists once the order has been answered, so an order whose response was
    lost has none. The SDK then finds the transaction from your own order id instead, and keeps the
    reference it gets back.

!!! note "Not the source of truth"
    Payment finality remains the server-to-server notification. This API lets your app re-open the
    right screen and never conclude "failed" from an interruption.

## Authorization and capture

For a backend that captures orders itself: `controller.authorize(...)`, `authorizations`, `pollAuthorizations()`,
`refreshAuthorization(orderId)` and `acknowledgeAuthorization(orderId)` place and follow an
`Authorization` order your backend captures or cancels. See
[Authorization and capture](authorization-and-capture.md).
