# Compose Multiplatform integration

This page shows how to render the shared card component, run a payment and handle 3DS, saved cards and interrupted payments from `commonMain`.

## Use the component

Render one `@Composable` from `commonMain`; it runs on Android and iOS. The raw PAN never leaves
the controller; `pay()` keeps the card token inside, `authorize()` returns it in memory for your backend (PCI). Your app owns the Pay button and calls `pay(...)`.

```kotlin { .expandable }
// commonMain: shared screen (renders on Android + iOS)
import androidx.compose.runtime.*
import com.hipay.card.cmp.HiPayCardController
import com.hipay.card.cmp.HiPayCardEntry
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.gateway.model.TransactionState
import kotlinx.coroutines.launch

@Composable
fun CardScreen() {
    val config = remember { HiPayConfig(username = "…", password = "…", environment = Environment.STAGE) }
    val controller = remember { HiPayCardController(config) }   // allowedNetworks: [] by default
    DisposableEffect(controller) { onDispose { controller.dispose() } }
    val scope = rememberCoroutineScope()

    HiPayCardEntry(controller)                                  // the shared card fields

    var status by remember { mutableStateOf<TransactionState?>(null) }

    // The card fields lock themselves while pay() runs (controller.isProcessing). Mirror it on
    // your own Pay button; no isPaying flag to maintain.
    Button(enabled = controller.canPay && !controller.isProcessing, onClick = {
        scope.launch {
            // HS signature computed by your backend. For a first stage test, see Testing on stage.
            val signature = signatureFromYourBackend("ORD-1", "10.00", "EUR")
            // The SDK presents any 3DS itself (iOS in-app session / Android Custom Tabs) and
            // returns the FINAL, server-confirmed tx. See "3DS presentation" below.
            val tx = controller.pay(
                orderId = "ORD-1", amount = "10.00", currency = "EUR",
                description = "Order ORD-1", redirectScheme = "yourscheme",
                authenticationIndicator = 0, signature = signature,
            )
            status = tx.state                       // COMPLETED / PENDING / DECLINED / ERROR
        }
    }) { Text("Pay") }
}
```

To compute a signature locally for a first test, see [Testing on stage](stage-testing.md).

The order `amount` carries exactly the decimals of its currency (ISO 4217): `"10.00"` in EUR (not
`"10"`), `"1200"` in JPY, `"12.345"` in TND. Any other form fails with a validation error before the
order is sent. Your backend signs it as described in [Order signature](order-signature.md).

!!! note "The card fields lock during payment"
    While `pay()` is in flight, the SDK exposes `controller.isProcessing` and `HiPayCardEntry`
    disables its fields on it, with no parameter to wire. Mirror it on your own Pay button.
    After a successful order the SDK clears the card (PCI), so `canPay` is false. A new payment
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

The order sends what the SDK models. For any other parameter the gateway accepts, such as a
per-order notification URL, a bank-statement descriptor or the basket, attach an `OrderOptions`:

```kotlin
val options = OrderOptions.Builder()
    .notifyUrl("https://your-backend.example/hipay/notify")   // overrides the back-office URL
    .softDescriptor("MY SHOP")                                // shown on the payer's statement
    .customData("internal_reference", "ORD-987465")           // your own data, shown in the back office
    .custom("shipping", "1.00")                               // a gateway parameter the SDK does not model
    .build()

gateway.requestNewOrder(order.withOptions(options), signature)
```

With the component, the same options are a parameter of the payment call itself:

```kotlin
val tx = controller.pay(/* … */, options = options)   // and payWithSavedCard(...)
```

`build()` throws `HiPayException` with `HiPayErrorCode.VALIDATION` if a value is rejected, so an
invalid `notifyUrl` fails before any order is created rather than at the gateway.

`withOptions` is a method rather than a constructor parameter, so future parameters never break your
build. The same `withOptions` exists on `ApplePayOrder`: a wallet payment ends in an ordinary order.

`custom(...)` refuses the fields the SDK owns: the signature-covered ones (`orderid`, `amount`,
`currency`), the card token, the return URLs, and the customer/shipping blocks, which have typed
parameters. `OrderOptions.RESERVED_FIELDS` is the full list.

PSD2 / 3DS2 data the SDK does not model, such as `merchant_risk_statement`, `previous_auth_info` or `account_info`, can be sent with `custom(...)` under their gateway names. See the [HiPay Order API reference](https://docs.hipay.com/references/api/online-payments/order) for their content.

!!! warning "`notifyUrl` is not covered by the order signature"
    `notifyUrl` overrides your account configuration and is **not covered by the order signature**,
    so a tampered build of your app could point the notification elsewhere. Notifications remain
    signed, so nothing can be forged in your name, but yours can be suppressed, leaving a
    reconciliation gap. Prefer the back-office setting in production and keep this for testing,
    unless you need to route notifications per order.

## One-click payments

A returning payer pays with a card saved on a previous purchase, with no card number and no security
code. One-click is **off by default**: nothing is stored and no card store is created until you
enable it.

```kotlin
val controller = HiPayCardController(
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
val controller = HiPayCardController(
    config,
    oneClickEnabled = true,
    confirmCardDeletion = true,   // optional; off by default
)
```

The dialog is always shown when the deletion comes from the screen-reader "Delete card" action,
because that path is a single step with no swipe to undo it.

The saved-card list is filtered by the same account rules as a new entry: a stored card on a
network your account no longer accepts is removed from the list.

Only a **token** is stored, never the card number or the security code. On Android it is
AES/GCM-encrypted with a non-exportable Keystore key and kept in the SDK's DataStore file; on iOS it
is held in the Keychain.

!!! tip "Android hardening"
    Exclude `datastore/hipay_saved_cards.preferences_pb` from backup in your app's
    `dataExtractionRules` / `fullBackupContent`, so a device transfer cannot carry an undecryptable
    blob.

!!! warning "`CARD_NO_LONGER_VALID`"
    A stored token can stop being accepted: the card expired, was replaced, or the issuer revoked
    it. The payment then fails with `HiPayErrorCode.CARD_NO_LONGER_VALID`, the card is removed from
    the list, and the payer must enter a card again. Handle this case explicitly: it is the one
    one-click failure that is not worth retrying.

## 3DS presentation

3DS presentation is turnkey and on by default. `pay(...)` presents the 3DS challenge and returns the
**final** transaction. The outcome is always confirmed with the server through `getTransaction`;
redirect parameters are never trusted. Choose the mode with
`threeDS = HiPayThreeDSMode.IN_APP_SESSION` (default) or `EXTERNAL_BROWSER`:

- **iOS** `IN_APP_SESSION`: an in-app `ASWebAuthenticationSession` captures the `yourscheme://`
  callback itself and closes automatically. **No host wiring.** `EXTERNAL_BROWSER` opens Safari:
  forward the return with `resume3DS` from the iOS host's `.onOpenURL`, and register the URL scheme.
- **Android** (both modes): Chrome Custom Tabs. Forward the deep-link return once, from the host
  `Activity.onNewIntent`:

```kotlin
// Android host only (the iOS in-app session needs nothing). Register the scheme in the manifest.
override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    intent.data?.let { controller.resume3DS(it.toString()) }   // SDK confirms + resumes pay()
}
```

!!! note "Dismissed challenge"
    On **any** return without the callback (sheet dismissed, Custom Tab or Safari closed without
    finishing), the SDK never assumes an abort. It checks the server state: a completed payment is
    reported `COMPLETED`, a genuine abort stays `FORWARDING` (not completed). If the server is
    **unreachable** during that check, `pay()` returns an indeterminate **`PENDING`** ("verification
    required") rather than a false abort or a thrown error. Query `getTransaction` later to resolve
    it.

!!! warning "A lost connection returns `PENDING`, not a failure"
    If the connection drops while the order is in flight (for example, an OS suspension during a long
    time in the background), the SDK cannot know whether the gateway took the payment, so `pay()`
    returns **`PENDING`** instead of throwing. Treat it as "to be verified", never as a failure: the
    payment may have been captured. It stays listed by the recovery API below.

## Interrupted payments

A payment can be interrupted in ways a callback cannot survive: the OS suspends your app during a 3DS
challenge and drops the connection, or the process is killed. The SDK records each payment it
starts, keyed on **your own order id**, so you can recover it afterwards.

```kotlin { .expandable }
@Composable
fun RecoveryScreen(config: HiPayConfig) {
    // A composable rather than a plain factory: Android needs a platform context, and Compose is
    // where a Multiplatform host can reach one.
    val recovery = rememberHiPayPaymentRecovery(config)
    var payments by remember { mutableStateOf(emptyList<HiPayPendingPayment>()) }
    val scope = rememberCoroutineScope()

    // Every call suspends: the secure store does blocking I/O.
    LaunchedEffect(recovery) { payments = recovery.unresolvedPayments() }

    payments.forEach { payment ->
        payment.orderId        // the id YOU passed to pay()
        payment.lastState      // PENDING while nothing final is known
        payment.referenceKnown // false ⇒ the order was never answered

        Button(onClick = {
            scope.launch {
                recovery.refreshPayment(payment.orderId, signature)   // asks the gateway
                recovery.acknowledge(payment.orderId)      // once you have recorded the outcome
                payments = recovery.unresolvedPayments()
            }
        }) { Text("Refresh") }
    }
}
```

You never handle a HiPay transaction reference: you query with the id you created, and the SDK keeps
the mapping. Nothing here re-submits an order: the stored entry holds no card token, so it cannot.

**An entry survives its own resolution.** Only `acknowledge(...)` removes it, or the end of its
lifetime: seven days for a payment left unanswered, forty-eight hours once final. Deleting it on
resolution would lose the case this API exists for: an app that stops between learning the outcome
and recording it. At most fifty entries are kept, oldest removed first, so a longer lifetime cannot
grow the cost of the payment path. Both lifetimes are arguments of `rememberHiPayPaymentRecovery(...)`,
so you can shorten them to test the flow.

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

For a backend that captures orders itself. Your backend captures or cancels with its private
credentials; the SDK cannot.

| Call | What it does |
|---|---|
| `controller.authorize(...)` | Places an `Authorization` order with 3DS in the SDK; returns the token, reference and transaction. |
| `controller.authorizations` / `pollAuthorizations()` | The orders it authorized, followed while the card view is on screen. |
| `controller.refreshAuthorization(orderId)` / `acknowledgeAuthorization(orderId)` | Reads an authorization now / forgets it once recorded. |
| `authorizeHiPayApplePayPayment(...)` | Apple Pay authorization (iOS), followed through the [recovery API](#interrupted-payments) with `hiPayApplePayAccountConfig(config, applePayConfig)`. |

Details, the token cases, limits and statuses: [Authorization and capture](authorization-and-capture.md).
