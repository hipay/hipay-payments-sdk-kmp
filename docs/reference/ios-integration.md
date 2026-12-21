# iOS integration

This page shows how to render the card component, run a payment and handle 3DS, saved cards and interrupted payments on iOS.

## Use the component

```swift
import HiPayCard
import HiPayCore

let config = HiPayConfiguration(username: "…", password: "…", environment: .stage)
@StateObject var card = HiPayCardEntryController(configuration: config) // allowedNetworks: [] by default

var body: some View { HiPayCardEntryView(controller: card) }
```

Pay (the card token never leaves the controller):

```swift
// HS signature computed by your backend. For a first stage test, see Testing on stage.
let signature = try await signatureFromYourBackend(orderId: orderId, amount: "10.00", currency: "EUR")
let tx = try await card.pay(
    orderId: orderId, amount: "10.00", currency: "EUR",
    description: "Order …", redirectScheme: "yourscheme",
    authenticationIndicator: 0,            // 0 bypass / 1 if-available / 2 mandatory 3DS
    signature: signature
    // threeDS: .inAppSession is the default, see "3DS presentation" below
)
switch tx.state {                          // tx is the FINAL state (3DS already handled)
case .completed: /* success */
case .pending:   /* pending */
case .declined:  /* declined */
default: /* error */
}
```

To compute a signature locally for a first test, see [Testing on stage](stage-testing.md).

The order `amount` carries exactly the decimals of its currency (ISO 4217): `"10.00"` in EUR (not
`"10"`), `"1200"` in JPY, `"12.345"` in TND. Any other form fails with a validation error before the
order is sent. Your backend signs it as described in [Order signature](order-signature.md).

!!! note "The card fields lock during payment"
    While `pay()` is in flight, the SDK exposes `controller.isProcessing` and `HiPayCardEntryView`
    disables its fields on it, with no parameter to wire. Disable your own Pay button the same way:
    `.disabled(!card.canPay || card.isProcessing)`.
    The SDK also clears the card after tokenization (PCI), so `canPay` is false after a successful
    payment. A new payment needs a fresh card entry.

## Payment progress

`controller.paymentPhase` reports which step the payment is on (`.tokenizing`, `.creatingOrder`,
`.authenticating`, `.confirming`) and is `nil` when idle. It is `@Published` and read-only, so you
can replace a generic spinner with your own wording:

```swift
if let phase = controller.paymentPhase { Text(myLabel(for: phase)) }
```

The payer-facing wording is yours: the SDK ships no localized strings for these phases.

## Optional gateway parameters

`pay(...)` and `payWithSavedCard(...)` send what the SDK models. For any other parameter the gateway
accepts, such as a per-order notification URL, a bank-statement descriptor or the basket, pass a
`HiPayOrderOptions`:

```swift
let options = HiPayOrderOptions(
    notifyUrl: "https://your-backend.example/hipay/notify",   // overrides the back-office URL
    softDescriptor: "MY SHOP",                                // shown on the payer's statement
    customData: ["internal_reference": "ORD-987465"],         // your own data, shown in the back office
    custom: ["shipping": "1.00"]                              // a gateway parameter the SDK does not model
)

let tx = try await card.pay(/* … */, options: options)
```

Every property is optional, and a `nil` one is not sent. `HiPayOrderOptions` is a struct with
defaulted properties rather than a builder, so properties added later stay source-compatible.

Validation happens when the order is built, so **`pay(...)` throws `HiPayError.validation`** on a
rejected value: a non-`http(s)` `notifyUrl`, a blank value, or a `custom` name the SDK owns. It
fails before any order is created rather than at the gateway. The rules are shared, so Android and
iOS refuse exactly the same inputs.

`customData` and `custom` are not interchangeable. Your own data goes through `customData`, which
fills the gateway's `custom_data`. The order schema accepts no arbitrary top-level parameter, so the
gateway refuses an invented name passed to `custom`.

`custom` rejects the names the SDK owns: the signature-covered ones (`orderid`, `amount`,
`currency`), the card token, the return URLs, and the customer/shipping blocks, which have typed
parameters.

PSD2 / 3DS2 data the SDK does not model, such as `merchant_risk_statement`, `previous_auth_info` or `account_info`, can be sent in `HiPayOrderOptions.custom` under their gateway names. See the [HiPay Order API reference](https://docs.hipay.com/references/api/online-payments/order) for their content.

!!! warning "`notifyUrl` is not covered by the order signature"
    `notifyUrl` overrides your account configuration and is **not covered by the order signature**,
    so a tampered build of your app could point the notification elsewhere. Notifications remain
    signed, so nothing can be forged in your name, but yours can be suppressed, leaving a
    reconciliation gap. Prefer the back-office setting in production.

## One-click payments

A returning payer pays with a card saved on a previous purchase, with no card number and no security
code. One-click is **off by default**: nothing is stored and no card store is created until you
enable it.

```swift
@StateObject var card = HiPayCardEntryController(
    configuration: config,
    oneClickEnabled: true,
    // Optional (default 3, clamped 1...10): how many cards show before "Show more".
    savedCardsDisplayCount: 3
)
```

**Place the component in a scrollable container.** `HiPayCardEntryView` renders a plain `VStack` and
never scrolls on its own. With one-click enabled, the payer can reveal every stored card at once with
"Show more" (up to 20 are kept), so the view can grow taller than the screen. Put it inside a
`ScrollView`, otherwise "Show less", "New card" and your own Pay button can end up off-screen and
unreachable:

```swift
ScrollView {
    HiPayCardEntryView(controller: card)
    // your Pay button
}
```

A saved-card row handles its own left swipe (to reveal the delete action) and shares the gesture
space with your scroll view: only a horizontal drag claims the row, so a vertical drag started
anywhere, including on a card, scrolls the page as usual.

Offer to save the card on a successful payment. The component asks the payer for consent:

```swift
let tx = try await card.pay(/* … */, saveCard: true)
card.lastSaveOutcome        // saved / notEligible / storageFailed
```

**Paying with a saved card needs no new call.** When the payer selects one, your existing `pay(...)`
uses the stored token, so your Pay button stays the single entry point:

```swift
card.savedCards             // [HiPaySavedCard]: maskedPan, network, holder, expiry
card.selectSavedCard(saved)
card.selectNewCard()        // back to card entry
await card.deleteSavedCard(saved)
await card.refreshSavedCards()
```

`payWithSavedCard(...)` exists for headless hosts that drive the choice themselves.

**How the payer deletes a card.** A left swipe or a long press on a row reveals a delete button.
Tapping it deletes the card; swiping the row back cancels. Since this takes two deliberate steps,
there is no confirmation dialog by default. Pass `confirmCardDeletion: true` if your checkout needs
one:

```swift
@StateObject var card = HiPayCardEntryController(
    configuration: config,
    oneClickEnabled: true,
    confirmCardDeletion: true      // optional; off by default
)
```

The dialog is always shown when the deletion comes from the screen-reader "Delete card" action,
because that path is a single step with no swipe to undo it.

The saved-card list is filtered by the same account rules as a new entry: a stored card on a
network your account no longer accepts is removed from the list.

Only a **token** is stored, never the card number or the security code. On iOS the token is held in
the Keychain.

!!! warning "`cardNoLongerValid`"
    A stored token can stop being accepted: the card expired, was replaced, or the issuer revoked
    it. The payment then fails with `HiPayError.cardNoLongerValid`, the card is removed from the
    list, and the payer must enter a card again. Handle this case explicitly: it is the one
    one-click failure that is not worth retrying.

## 3DS presentation

3DS presentation is turnkey and on by default. `pay(...)` **presents the 3DS challenge itself** and
returns the **final**, server-confirmed transaction: you do not open a browser, parse the callback,
or call `getTransaction`. The `threeDS:` parameter selects one of two modes:

- **`.inAppSession`** (default): an in-app `ASWebAuthenticationSession`. It captures the
  `yourscheme://` redirect itself and closes automatically, so the app never gets stuck and needs
  **no host wiring**.
- **`.externalBrowser`** (opt-out): the 3DS challenge opens in external Safari. The SDK still
  confirms the outcome, but the return comes back through your app's URL scheme, so you must forward
  it once:

```swift
// Only needed for .externalBrowser; harmless otherwise. Register the scheme in Info.plist.
.onOpenURL { url in card.resume3DS(url) }
```

`pay(..., threeDS: .externalBrowser)` then suspends until that forward arrives and returns the
final transaction. In both modes the outcome is always confirmed with the server through
`getTransaction`; redirect parameters are never trusted. For full manual control, use the headless
`HiPayCore` path instead. See
[Manual 3DS confirmation](ios-advanced-integration.md#manual-3ds-confirmation).

!!! note "Dismissed challenge"
    On **any** return without the callback (sheet or Safari closed without finishing), the SDK never
    assumes an abort. It checks with the server: a payment that actually completed comes back
    `.completed`, a genuine abort stays `.forwarding`. If the server is **unreachable** during that
    check, `pay()` returns an indeterminate **`.pending`** ("verification required") rather than a
    false abort or a thrown error. Query `getTransaction` later to resolve it.

!!! warning "A lost connection returns `.pending`, not a failure"
    If the connection drops while the order is in flight (for example, an OS suspension during a long
    time in the background), the SDK cannot know whether the gateway took the payment, so `pay(...)`
    returns **`.pending`** instead of throwing. Treat it as "to be verified", never as a failure: the
    payment may have been captured. It stays listed by the recovery API below.

## Interrupted payments

A payment can be interrupted in ways a callback cannot survive: the OS suspends your app during a 3DS
challenge and drops the connection, or the process is killed. The SDK records each payment it
starts, keyed on **your own order id**, so you can recover it afterwards.

```swift
let recovery = hiPayPaymentRecovery(configuration: configuration)   // build it at launch; it is cheap

for payment in try await recovery.unresolvedPayments() {            // reads the device, not the network
    payment.orderId        // the id YOU passed to pay()
    payment.lastState      // .pending while nothing final is known
    payment.referenceKnown // false ⇒ the order was never answered

    let refreshed = try await recovery.refreshPayment(orderId: payment.orderId, signature: signature)
    _ = try await recovery.acknowledge(orderId: payment.orderId)    // once you have recorded the outcome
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
`refreshAuthorization(orderId:)`, `acknowledgeAuthorization(orderId:)` and
`HiPayApplePayPayment.authorize(...)` place and follow an
`Authorization` order your backend captures or cancels. See
[Authorization and capture](authorization-and-capture.md).
