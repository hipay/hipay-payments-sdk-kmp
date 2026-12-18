# Authorization and capture

For a backend that finalises orders itself: the app **authorizes**, your backend **captures**,
captures partially or **cancels**. Next to `pay()` (a `Sale`: authorized and captured at once), the
card controller offers `authorize(...)` and Apple Pay offers an authorization entry point. Both place
an **`Authorization`** order, with 3DS handled by the SDK exactly as for a payment.

Available on Compose Multiplatform (Android and iOS), native Android and native Swift, with the same
names and results.

**The SDK never captures.** A capture needs your **private** API credentials, which must never ship
in an app. The gateway refuses a capture made with the app's credentials (`401`,
"Insufficient Privilege").

## Card

`authorize(...)` takes the same parameters as `pay()` and returns a `HiPayAuthorization` (Swift:
`HiPayCardAuthorization`): the card `token`, the `transactionReference` and the final transaction,
`completed` with status `116` once authorized.

```kotlin
// Compose Multiplatform and Android
val auth = controller.authorize(
    orderId = orderId, amount = "10.00", description = "Order $orderId",
    redirectScheme = "myapp", signature = signatureFromYourBackend,
)
sendToBackend(orderId, auth.transactionReference, auth.token)
```

```swift
// Swift
let auth = try await controller.authorize(
    orderId: orderId, amount: "10.00", description: "Order \(orderId)",
    redirectScheme: "myapp", signature: signatureFromYourBackend
)
try await sendToBackend(orderId, auth.transactionReference, auth.token)
```

Every call places an `Authorization`; only the token changes:

| Card | Token returned | Card saved |
|---|---|---|
| New card | single-use, consumed by the order | no |
| New card, `saveCard = true` (or the "Save this card" switch) | reusable | only if authorized (`116`) |
| Saved card selected (one-click, `one_click=1`) | the stored reusable token | already saved; `saveCard` ignored |

The token stays in memory: the SDK never persists it outside a saved card, and never logs it. It
comes back whatever the outcome: reuse a reusable token only once your server has checked the order
at `116`.

A second `authorize()` while a payment is in flight on the same controller is refused, and no order
is placed.

Without the card component (headless, advanced), you place the order yourself: see the headless
sections of the [Android](android-advanced-integration.md#authorization-without-the-card-component),
[Compose Multiplatform](cmp-advanced-integration.md#authorization-without-the-card-component) and
[iOS](ios-advanced-integration.md#authorization-without-the-card-component) pages. No
automatic follow-up there: your backend reconciles by `orderId`.

## Apple Pay

`authorizeHiPayApplePayPayment(config, applePayConfig, order)` (Compose Multiplatform, iOS) and
`HiPayApplePayPayment.authorize(configuration:applePay:order:)` (Swift) run the same sheet, checks
and outcomes as the payment, placing an `Authorization` (`eci=7`, `authentication_indicator=0`).
In Kotlin the call returns a `HiPayApplePayAuthorization`: read its `result`. `Completed` means the
gateway finished the order: read the transaction `status` (`116` = authorized).

No token is returned: the Apple Pay token is single-use and the order consumes it. For a reusable
token, use the Apple Pay subscription flows. On Android the function throws
`UnsupportedOperationException`.

The order is recorded in the recovery store of the account that placed it: follow it with the
recovery API on that account, `hiPayApplePayAccountConfig(config, applePayConfig)` in Kotlin,
`applePay.recoveryConfiguration(for: configuration)` in Swift. In Swift, the recovery API is in `HiPayCard`: add that product too.

Apple Pay subscriptions place a `Sale` only, with no authorization variant: see
[Apple Pay subscriptions](apple-pay-subscriptions.md).

## Capture and cancel

Your backend calls `POST /v1/maintenance/transaction/{transactionReference}` with
`operation=capture` or `operation=cancel`, authenticated with your private credentials.

Never trust the reference or the token the app sends: before capturing or reusing, your backend
checks them against its own order (amount, status `116`, token) from the server notification or an
HS-signed read by `orderid`.

- **Partial capture:** send an `amount` lower than the authorized one; capture the rest later or
  cancel it.
- **Expiry:** capture within the validity the card network grants (commonly 7 days); past that the
  funds are released and the capture fails.
- **Token reuse:** with a reusable token (`saveCard` or one-click), your backend places the next
  orders itself, with `one_click=1`, and only once the authorization was checked at `116`.

## Lost response

When the order's response is lost (network failure or `5xx`), `authorize()` does not throw: it
returns a `pending` transaction with a **null `transactionReference`**. Reconcile by your own
`orderId` (`GET /v1/transaction?orderid=…`, HS-signed like the order); the SDK does the same while it
polls. A `4xx` refusal is thrown: no order exists. Retrying with the same `orderId` is refused by
the gateway (`3010004`, already paid): the error is thrown and the SDK keeps following the first order.

## Errors

| Case | Kotlin | Swift | What to do |
|---|---|---|---|
| Order refused (`4xx`) | `HiPayException` (`API` or `CLIENT`) | `.api` or `.client` | No order exists; nothing is followed. |
| `orderId` already used (`3010004`) | `HiPayException` (`API`) | `.api(code: 3010004, …)` | The first order exists and stays followed: read it before retrying with a new `orderId`. |
| Lost response (network, `5xx`) | no error: `pending` | no error: `pending` | Follow it; reconcile by `orderId`. |
| Second `authorize()` while a payment is in flight | `HiPayException` (`VALIDATION`) | `.validation` | No order placed; wait for the first call. |
| Refresh of an order the device could not record | `HiPayException` (`VALIDATION`) | `.validation` | The order may exist: reconcile by `orderId` from your backend. |

## Following the authorization

The controller lists the orders it authorized in `authorizations`, newest first:
`HiPayPendingPayment` in Kotlin, `HiPayPendingAuthorization` in Swift. The list lives in memory: it is
empty after a relaunch, while open orders stay visible through the recovery API. Read `isOpen`
rather than interpreting `status`: an entry stays open at `116` (authorized), `112`, `142` or `117`
(capture requested); any other status closes it (`118` captured, `115` cancelled, `113` refused…). A
closed entry never reopens, but a refresh may move it from one final status to another.

`pollAuthorizations()` reads each open order after 5, 10, 20 then every 30 s, for 10 minutes at most,
and stops on a `401`. The Compose Multiplatform card view runs it while on screen; on native Android
and Swift, run it from a scope tied to your screen (Swift: a `.task`). One polling runs at a time.

| Call | Does | Returns |
|---|---|---|
| `refreshAuthorization(orderId)` | Reads the order now, with the signature of its `authorize()` call, and updates the list. | The entry, or `null` for an order this controller did not authorize. Throws on a `401`, a network failure, or when the store could not record the order. |
| `acknowledgeAuthorization(orderId)` | Removes the entry from the recovery store and the list, once you have recorded the outcome. | `true` if an entry was removed, `false` if there was none. |

```kotlin
val entry = controller.refreshAuthorization(orderId)   // e.g. status "118", isOpen = false
if (entry != null && !entry.isOpen) {
    recordOutcome(orderId, entry.status)               // your own bookkeeping first
    controller.acknowledgeAuthorization(orderId)
}
```

After a process restart there is no controller: use the recovery API (`unresolvedPayments()`,
`refreshPayment(orderId, signature)`, `acknowledge(orderId)`), with the signature your backend
recomputes. Payment finality still belongs to your server notification.

## Compatibility

- Compose Multiplatform iOS: `createPendingPaymentStore` is deprecated; follow payments with
  `rememberHiPayPaymentRecovery`.
- A closed recovery entry never reopens, sales included: a later open answer only adds its reference.
- The recovery store gained fields: an app downgraded to 1.2.x reads it as empty.
