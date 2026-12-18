# Apple Pay

Accept Apple Pay in your iOS app, natively in Swift or from Compose Multiplatform. This page assumes your Merchant IDs, certificate and HiPay account are ready: see [Apple Pay - App](../guide/apple-pay-app.md).

## Add the SDK

=== "Swift"

    In Xcode, add the **`HiPayCore`** and **`HiPayApplePay`** products of the `hipay-payments-sdk-ios`
    package (from 1.3.0), then import both:

    ```swift
    import HiPayCore
    import HiPayApplePay
    ```

=== "Compose Multiplatform"

    ```kotlin
    commonMain.dependencies {
        implementation("com.hipay.payments:applepay-cmp:1.3.0")
        // Only to follow Apple Pay authorizations (rememberHiPayPaymentRecovery).
        implementation("com.hipay.payments:card-cmp:1.3.0")
    }
    ```

## Configure the SDK

=== "Swift"

    ```swift
    let applePay = HiPayApplePayConfiguration(
        merchantIdentifier: "merchant.com.yourcompany",
        privateKeyPassword: "…",              // the .p12 export password
        merchantDisplayName: "Your Company",  // shown on the Apple Pay sheet's total line
        applePayUsername: nil                 // only for a dedicated Apple Pay account
    )
    ```

=== "Compose Multiplatform"

    ```kotlin
    val applePay = HiPayApplePayConfig(
        merchantIdentifier = "merchant.com.yourcompany",
        privateKeyPassword = "…",              // the .p12 export password
        merchantDisplayName = "Your Company",  // shown at the top of the Apple Pay sheet
        // Only for a dedicated Apple Pay account.
        applePayUsername = null,
        // Optional. Narrows what the account already accepts, never widens it.
        allowedNetworks = emptyList(),
    )
    ```

`privateKeyPassword` is the password you chose when exporting the `.p12`. It is not a HiPay credential and is unrelated to your account passphrase.

`applePayUsername` is set only for a dedicated Apple Pay account. That account must have the same API password as your main account: the SDK authenticates it with this username and that password.

Ship the staging Merchant ID in your staging build and the production one in production: a mismatch only shows at payment time.

The entitlement `com.apple.developer.in-app-payments` is a list, so one build can be entitled to several Merchant IDs and choose one at runtime, among those it was signed for. PassKit refuses any identifier missing from the entitlement, which is fixed at build time.

## Show the button

=== "Swift"

    ```swift
    HiPayApplePayButton(style: .automatic, type: .buy, isAvailable: available) {
        // start the payment
    }
    ```

=== "Compose Multiplatform"

    ```kotlin
    HiPayApplePayButton(
        onTap = { /* start the payment */ },
        isAvailable = available,    // required, see below
        style = HiPayApplePayButtonStyle.AUTOMATIC,
        type = HiPayApplePayButtonType.BUY,
    )
    ```

`isAvailable` is required and has no default. Start it at `false` and set it from the availability check below. The SDK cannot pick a safe default: `canMakePayments()` is `true` on any Apple Pay-capable device, even with no card in the Wallet, so the button would show and the payment would fail.

Availability needs three conditions: the device can pay, your HiPay account is contracted for a network Apple Pay can route, and your optional restriction leaves at least one of them. Ask the SDK:

=== "Swift"

    ```swift
    let availability = try await HiPayApplePayPayment.availability(
        configuration: hipayConfiguration,
        currency: "EUR"
    )
    if availability.isAvailable { /* show the button */ }
    ```

=== "Compose Multiplatform"

    ```kotlin
    val eligibility = resolveHiPayApplePayAvailability(
        config = hipayConfig,
        currency = "EUR",
    )
    if (eligibility.state == ApplePayEligibilityState.AVAILABLE) { /* show the button */ }
    ```

When Apple Pay is unavailable, the result also gives a **reason**. Log it or show it to your support team: a button that does not appear is otherwise hard to diagnose.

Read the reason together with the network list. `DEVICE_NO_USABLE_CARD` covers two causes:

<table markdown>
<colgroup>
<col width="317" />
<col width="415" />
</colgroup>
<thead markdown>
<tr markdown>
<th markdown="span">Networks</th>
<th markdown="span">Meaning</th>
</tr>
</thead>
<tbody markdown>
<tr markdown>
<td markdown="span">Empty</td>
<td markdown="span">The device cannot pay: `canMakePayments()` is false. Unrelated to cards or to your account.</td>
</tr>
<tr markdown>
<td markdown="span">Not empty</td>
<td markdown="span">Your account routes only these networks, and the Wallet holds no card on any of them.</td>
</tr>
</tbody>
</table>

For example, a Wallet with Visa and Mastercard test cards is unavailable if your account routes only CB. Amex is never routable through Apple Pay at HiPay, whatever your account.

An error thrown by the check is a different case: the check itself failed, for example because of wrong credentials or an unreachable gateway. Do not treat it as "unavailable", or a configuration error looks like a device without a card.

## Pay

The SDK presents the Apple Pay sheet. One call presents it, tokenizes the authorized payment, creates the order, handles any authentication step and returns the outcome. You do not use PassKit directly.

=== "Swift"

    ```swift { .expandable }
    let outcome = try await HiPayApplePayPayment.pay(
        configuration: hipayConfiguration,
        applePay: applePay,
        order: HiPayApplePayOrder(
            orderId: "ORDER-123",
            amount: "10.00",
            currency: "EUR",
            countryCode: "FR",         // your merchant country, required by PassKit
            description: "…",
            redirectScheme: "yourscheme",
            signature: signature       // computed by your backend, as for a card payment
        )
    )
    switch outcome {
    case .completed:    break  // paid
    case .declined:     break  // the wallet authorized, the gateway refused
    case .pending:      break  // look the transaction up to settle it
    case .notCompleted: break
    case .cancelled:    break  // the customer closed the sheet, not an error
    case .unknown:      break  // reconcile on the order id
    }
    ```

=== "Compose Multiplatform"

    ```kotlin
    val result = runHiPayApplePayPayment(
        config = hipayConfig,
        applePayConfig = applePay,
        order = ApplePayOrder(
            orderId = "ORDER-123",
            amount = "10.00",
            currency = "EUR",
            countryCode = "FR",
            description = "…",
            redirectScheme = "yourscheme",
            signature = signature,
        ),
    )
    ```

    On Android, `runHiPayApplePayPayment` throws `UnsupportedOperationException`: check `hiPayApplePaySupported()` first.

The order `amount` carries exactly the decimals of its currency (ISO 4217): `"10.00"` in EUR (not
`"10"`), `"1200"` in JPY, `"12.345"` in TND. Any other form fails with a validation error before the
order is sent.

Sign the order as you sign a card order ([Order signature](order-signature.md)): `signature` is computed by your backend, the SDK never computes one, and your passphrase never reaches the app. If your account requires signed orders, an unsigned Apple Pay order is refused like an unsigned card order.

`cancelled` is the customer's normal way out, not an error. The call throws in three cases:

- **Invalid input, or a payment already in progress** (`validation`): nothing is presented. A double tap cannot create two orders.
- **The gateway refused the request** (`api`, `client`): no order was created.
- **The gateway could not be reached or failed** (`network`, `server`): the order may exist. Reconcile on `orderId` before any new attempt.

!!! warning "The order is never retried"
    The SDK submits the order once. If the outcome cannot be determined, it says so instead of resubmitting, since a retry could authorize the payment twice. Reconcile on the same `orderId`.

To capture later from your backend, authorize instead of paying: see [Authorization and capture](authorization-and-capture.md).

For a subscription, see [Apple Pay subscriptions](apple-pay-subscriptions.md).

## Optional gateway parameters

An Apple Pay payment ends in an ordinary order, so it takes the same options as a card payment.

=== "Swift"

    The options are a property of the order:

    ```swift
    let order = HiPayApplePayOrder(
        orderId: orderId, amount: "12.00", currency: "EUR",
        countryCode: "FR", description: "Order …", redirectScheme: "yourscheme",
        signature: signature,
        options: HiPayOrderOptions(
            notifyUrl: "https://your-backend.example/hipay/notify",
            softDescriptor: "MY SHOP"
        )
    )
    ```

    A rejected value makes `HiPayApplePayPayment.pay(...)` throw `HiPayError.validation` before the sheet is presented, so the customer never sees a sheet for an order that cannot be created.

=== "Compose Multiplatform"

    The options are attached to the order:

    ```kotlin
    val options = OrderOptions.Builder()
        .notifyUrl("https://your-backend.example/hipay/notify")
        .softDescriptor("MY SHOP")
        .build()

    val order = ApplePayOrder(/* … */).withOptions(options)
    ```

The rules are those of the card payment, including that `notifyUrl` is not covered by the order signature: see "Optional gateway parameters" on the integration page of your platform.

## Privacy

No card data reaches your app: Apple hands over a payload encrypted for the certificate installed at HiPay. Apple exempts payment information entered outside your app when you never have access to it, so an integration with Apple Pay only declares no payment information. The exemption does not cover the card field.

The SDK still reports the payment journey to HiPay, with your order id, the HiPay transaction reference and the amount, and this has to be declared. See [Privacy and store declarations](privacy.md).

## Troubleshooting

??? question "The sheet never opens"
    Apple Pay capability missing, or provisioning profiles not regenerated after enabling it.

??? question "The button never appears"
    Apple Pay is unavailable: read the reason and the network list, see [Show the button](#show-the-button).

??? question "Unavailable with a Wallet full of cards"
    Your account routes only networks you hold no card for, often CB only. Amex never counts.

??? question "Unavailable on the Simulator"
    `canMakePayments()` is false until a test card is added in _Settings_, _Wallet_.

??? question "merchantIdentifier rejected when the sheet opens"
    It is not in the app's entitlement, or the profile was not regenerated.

??? question "Payment fails at tokenization"
    Wrong `.p12` password, or the certificate is not installed on your HiPay account.

??? question "Works in staging, fails in production"
    Production Merchant ID and certificate not created, or the staging one shipped.

Setup steps are in [Apple Pay - App](../guide/apple-pay-app.md).
