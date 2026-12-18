# Getting started

Choose the integration that matches your app, then follow its configuration and integration pages. Prepare your HiPay account first: see [Accept Payments on Mobile app](../guide/overview.md).

## Pick your integration

| You are building | Start with | You depend on |
|---|---|---|
| A native Android app (Jetpack Compose) | [Android configuration](android-configuration.md) | `com.hipay.payments:card` |
| A native iOS app (SwiftUI) | [iOS configuration](ios-configuration.md) | SPM products `HiPayCard` and `HiPayCore` |
| A Kotlin or Compose Multiplatform app | [Compose Multiplatform configuration](cmp-configuration.md) | `com.hipay.payments:card-cmp` |

Each platform has three pages:

- **Configuration**: requirements, installation, accepted networks, style and language.
- **Integration**: the card component, the payment, one-click, 3DS and interrupted payments.
- **Advanced integration**: transaction lookup and manual 3DS confirmation; on Android and Compose
  Multiplatform, your own payment form on the headless core.

Apple Pay is on its own page: [Apple Pay](apple-pay.md). Then, as needed:
[Authorization and capture](authorization-and-capture.md), [Order signature](order-signature.md),
[Apple Pay subscriptions](apple-pay-subscriptions.md). Moving from an earlier version:
[Upgrading to 1.3.0](../upgrading.md#to-130).

## Versions

One version number covers everything: the Android artifacts, the iOS XCFramework and its SPM tag. Pin
the same version on every platform of a project.

The documentation of each released version, the changelog and the upgrade notes are on the
[versioned documentation site](https://hipay.github.io/hipay-payments-sdk-kmp/).

Deprecations are announced by the compiler at your call site, `@Deprecated` in Kotlin and
`@available(*, deprecated:)` in Swift, with the replacement in the message. A deprecated API is kept
for at least one minor version before it is removed.
