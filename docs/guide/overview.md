# Accept Payments on Mobile app

The HiPay Payments Mobile SDK accepts card payments and Apple Pay in your Android, iOS and Compose
Multiplatform apps. This page describes what the SDK does and what to prepare before writing code.
The integration itself is in the [SDK Reference](../reference/getting-started.md).

## What the SDK gives you

- A card-entry component with live validation, network detection and co-branding: CB and Bancontact
  are resolved with HiPay, and the domestic network is selected by default.
- 3DS authentication presented by the SDK, with the final transaction returned to your app.
- One-click payments with cards saved on a previous purchase.
- Apple Pay on iOS.
- Authorization, then capture or cancellation by your backend: [Authorization and capture](../reference/authorization-and-capture.md).
- Apple Pay subscriptions (iOS 16): [Apple Pay subscriptions](../reference/apple-pay-subscriptions.md).
- Recovery of a payment interrupted by the app going to the background, a crash or a kill.
- French, English and Italian, following the device language, and a style contract shared by the
  three platforms.

Card data never reaches your app: you receive a token, never a card number, and nothing on the card
path is logged. What does leave the device, and what you declare when you publish your app, is in
[Privacy and store declarations](../reference/privacy.md).

## Before you start

Before you integrate the SDK, make sure you have the following accounts, credentials and configuration in place:

- **A HiPay test account and a production account**: to get them, contact your account manager or write to [support@hipay.com](mailto:support@hipay.com).
- **Public API credentials, used by the app**: you find them in the HiPay Console _"Old interface > Integration"_ section. Repeat this for your test account and for your production account.
- **A backend that computes the signature of each order**: this runs on your own server, which uses the secret passphrase of your HiPay account to sign each order. See [Order signature](../reference/order-signature.md).
- **A notification URL that receives the final status of each payment**: you set it in the HiPay Console _"Old interface > Integration"_ section. For details, see [server-to-server notifications](https://docs.hipay.com/references/api/webhooks).
- **A URL scheme for your app, to return from a 3DS challenge**: you declare it in your app configuration. The steps are described in the 3DS section for your platform.
- **For Apple Pay, an Apple Developer account and a certificate**: the setup is explained in [Apple Pay - App](apple-pay-app.md).

!!! warning "Keep secrets on your backend"
    The app only carries public credentials. The secret passphrase and the private API credentials
    stay on your backend: the app receives the signature of each order, never the passphrase.

## How a payment works

```mermaid
sequenceDiagram
    participant App as Your app
    participant SDK as HiPay SDK
    participant Backend as Your backend
    participant HiPay as HiPay
    App->>Backend: Order id, amount, currency
    Backend-->>App: Order signature
    App->>SDK: pay(order, signature)
    SDK->>HiPay: Card tokenization
    SDK->>HiPay: Order with the token and the signature
    opt 3DS challenge
        SDK->>HiPay: Challenge presented to the customer
    end
    SDK-->>App: Final transaction
    HiPay->>Backend: Server-to-server notification
```

The transaction the SDK returns lets your app show the right screen. The server-to-server
notification remains the source of truth for the payment status: base your order fulfilment on it.

## Test, then go live

Use your test account and the [test cards](https://docs.hipay.com/guides/online-payments/payment-methods/payment-method-tests) in the stage environment. To go live, switch the SDK to the production environment, use the public credentials of your production account, and have your backend sign orders with the production passphrase.
