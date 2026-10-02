# Advanced mode (experimental)

For a backend that finalises orders itself. It is part of the **standard Compose Multiplatform
integration** (the `HiPayCardEntry` component and its controller, and the Apple Pay button flow), not of
the headless core. It covers two authorizations: the card, with `authorize()`, and Apple Pay
([Apple Pay](#apple-pay)). Next to `pay()`, the Compose Multiplatform card
controller offers `authorize(...)`: it places an **`Authorization`** order instead of a sale, runs 3DS
in the SDK exactly as `pay()` does, and returns a `HiPayAuthorization`: the card `token`, the
`transactionReference` and the final `Transaction` (`completed`, status `116` once authorized). Your
backend then captures or cancels it.

**The SDK cannot capture an authorization.** A capture requires your **private** API credentials,
which must never ship in an app. Your backend captures; see [Capture and cancel](#capture-and-cancel).
To authorize and capture in one step from the app, use `pay()` (a `Sale`).

**Compose Multiplatform only**, Android and iOS. On Android the CMP controller delegates to the native
card controller, which therefore carries the same experimental functions; that is an implementation
detail, not a supported native integration. Native iOS and the Swift SDK are out of scope.

## Opt in

The API is experimental: its shape may change in a minor release. Opt in where you call it.

```kotlin
@OptIn(HiPayExperimentalApi::class)
suspend fun checkout(controller: HiPayCardController) {
    val auth = controller.authorize(
        orderId = orderId, amount = "10.00", description = "Order $orderId",
        redirectScheme = "myapp", signature = signatureFromYourBackend,
    )
    sendToBackend(orderId, auth.transactionReference, auth.token)
}
```

## Capture and cancel

Your backend calls the gateway maintenance API, `POST /v1/maintenance/transaction/{transactionReference}`
with `operation=capture` or `operation=cancel`, authenticated with your **private** API credentials.

Why not from the app: the SDK only holds the credentials an app may carry. They create and read orders
because each request carries the HS signature your backend computes, but they cannot capture, refund
or cancel. Measured on stage, the maintenance API refuses them (`401`, "Insufficient Privilege"), with
Basic auth and with the order's HS signature alike. A credential that can capture would let anyone who
extracts it from the app capture, refund or cancel on your account, so it stays on your server.

- **Partial capture:** send an `amount` lower than the authorized one. What is left can be captured
  later or cancelled.
- **Expiry:** an authorization does not last. Capture it within the validity the card network grants
  (commonly 7 days); past that the funds are released and the capture fails.
- **Confirm from the app:** once your backend has captured, call the controller's `refresh(orderId)`,
  or let the polling see it while the card view is on screen. `117` (capture requested) keeps the
  entry open until it settles. See [Refresh and acknowledge](#refresh-and-acknowledge).

## Lost response

When the order's response is lost, `authorize()` does not throw: it returns the token, a `pending`
transaction and a **null `transactionReference`**. Reconcile by your own `orderId`
(`GET /v1/transaction?orderid=…`, signed like the order); the SDK does the same while it polls.

## One-click and saved cards

The returned `token` is **in memory only**. The SDK never persists the signature, and keeps a token
only when a card is saved, in its saved-card store.

- **One-click:** select a saved card (the payer does it in the component, or call
  `selectSavedCard(card)`), then call `authorize()`. It routes through the card's stored **multi-use**
  token exactly as `pay()` does, and returns that token.
- **Saving a card:** `authorize(..., saveCard = true)`, or the payer turning on the component's "Save
  this card" switch, saves the card on a first, authenticated payment and returns its **reusable**
  token. Your backend can place recurring orders from it. `saveCard` is ignored when a saved card is
  selected.
- **New card without `saveCard`:** the token is single-use and the order consumes it.

### Why the token comes from `authorize()`

Tokenizing on your side would move 3DS/SCA and payment recovery out of the SDK. A single-use token is
consumed by one order, and a reusable token must come from a first authenticated payment. `authorize()`
covers both: one-click through a selected saved card, and a reusable token with `saveCard = true`.

## Following the authorization

An authorized order stays unresolved in the recovery store until the SDK sees it captured or
cancelled, or you call `acknowledge(orderId)`. While `HiPayCardEntry` is on screen, the controller
polls the orders it authorized and publishes them in `controller.authorizations`
(`StateFlow<List<HiPayPendingPayment>>`). Read `isOpen` to know whether an entry still waits for
your backend, rather than interpreting `status` yourself; `isAuthorization` tells it from a sale.

- Each order on its own schedule: 5 s, 10 s, 20 s, then 30 s, restarting each time the card view
  appears.
- At most 10 minutes from the moment the order was recorded.
- It carries on while the order is pending or in 3DS, completed without a status yet, or at status
  `116`, `112`, `142` or `117`, and stops otherwise, on an entry already acknowledged, or on a `401` (bad signature). Other failures are
  retried on the next beat.

An entry left open (cap reached, `401`, app killed) is closed by `acknowledge(orderId)` or by the
recovery store's 7-day lifetime. Payment finality still belongs to your server notification.

## Refresh and acknowledge

Polling is automatic but bounded. Two controller calls let you act on an order yourself, and both update
`authorizations` at once, even for an order the polling no longer follows:

| Call | What it does | Returns |
|---|---|---|
| `refresh(orderId)` | Reads the order's current state from the gateway now, with the signature of its `authorize()` call, and records it. | The updated entry (`status`, `isOpen`), or `null` for an order this controller did not authorize. Throws on a `401` or a network failure. |
| `acknowledge(orderId)` | Tells the SDK you have recorded the outcome: the entry leaves the recovery store and the list. | `true` if an entry was removed. |

Typical flow once your backend has captured:

```kotlin
val entry = controller.refresh(orderId)        // e.g. status "118", isOpen = false
if (entry != null && !entry.isOpen) {
    recordOutcome(orderId, entry.status)        // your own bookkeeping first
    controller.acknowledge(orderId)             // then let the SDK forget it
}
```

- **Refresh when you need the answer now**: right after your backend reports a capture or a cancel, or
  when the polling has stopped (10-minute cap, card view gone). `117` (capture requested) is still
  open: refresh again later.
- **Acknowledge only after you have stored the outcome.** Until then the entry is your safety net: if
  the app dies in between, the order is still there to find.
- **After a process restart** there is no controller and no signature in memory. Use the recovery API,
  `HiPayPaymentRecovery.unresolvedPayments()`, `refreshPayment(orderId, signature)` and
  `acknowledge(orderId)`, with the signature your backend recomputes from the entry's amount and
  currency.
