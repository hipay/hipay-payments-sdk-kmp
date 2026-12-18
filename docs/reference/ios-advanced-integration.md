# iOS advanced integration

This page covers transaction lookup, manual 3DS confirmation and authorization without the card component with the headless `HiPayCore` API.

## Transaction lookup

Read a transaction's authoritative state from the gateway, by HiPay transaction reference:

```swift
import HiPayCore

let payment = HiPayPayment(configuration: config)
let tx = try await payment.getTransaction(reference: reference, signature: signature)
```

`getTransaction` throws a `HiPayError` on failure. An account that signs its orders refuses an
unsigned read with `401`, so pass the HS signature your backend computed for that order.

The Swift API has no general lookup by order id; Kotlin has one (`GatewayClient.getTransactionByOrderId`).
On iOS, `refreshPayment(orderId:signature:)` of the
[interrupted payments](ios-integration.md#interrupted-payments) API reads a payment by your order id,
only if the SDK recorded it on this device and it was not acknowledged or expired; it returns `nil`
otherwise.

## Manual 3DS confirmation

Use this only if you bypass the turnkey presentation (headless `HiPayCore`, or your own browser).
Register the redirect scheme in **Info.plist** (`CFBundleURLTypes` → `CFBundleURLSchemes` =
`yourscheme`), then confirm the outcome with the reference you captured before 3DS:

```swift
import HiPayCore

.onOpenURL { url in
    Task {
        let cb = try HiPay.parseCallback(url)                      // orderId, status, queryParams
        let reference = capturedReference ?? cb.queryParams["reference"]   // prefer the captured one
        let payment = HiPayPayment(configuration: config)
        let tx = try await payment.getTransaction(reference: reference, signature: signature) // authoritative
        // render .completed / .pending / .declined
    }
}
```

The outcome is always confirmed with the server; never trust the redirect parameters as the result.

## Authorization without the card component

`HiPayPayment.requestCardOrder(...)` places an `Authorization` with `operation: .authorization`
(default `.sale`); your backend captures or cancels it, see
[Authorization and capture](authorization-and-capture.md). Nothing follows it: a lost response or
a gateway `5xx` throws, and your backend reconciles by `orderId`. Handle 3DS as in
[Manual 3DS confirmation](#manual-3ds-confirmation).

`cardToken` is a reusable token you already hold, such as the one `authorize(saveCard: true)` returned.
Pass its brand in `paymentProduct`, as your backend received it (`payment_product`), and `oneClick: true`.

```swift
let tx = try await HiPayPayment(configuration: config).requestCardOrder(
    orderId: orderId, amount: "10.00", description: "Order \(orderId)",
    cardToken: savedToken, paymentProduct: savedBrand, redirectScheme: "myapp",
    signature: signatureFromYourBackend, oneClick: true, operation: .authorization
)
```
