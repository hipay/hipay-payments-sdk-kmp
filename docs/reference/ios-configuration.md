# iOS configuration

The iOS SDK provides a SwiftUI card-entry component and a headless payment API, built on a binary KMP `XCFramework` and exposed by a 100% Swift facade split into three SPM products: `HiPayCore` (headless), `HiPayCard` (UI) and `HiPayApplePay` (Apple Pay, opt-in). `pay()` presents the 3DS challenge itself and returns the final, server-confirmed transaction.

## Requirements

- Xcode, Swift 5.9+/6
- Targets: `iosArm64` (device) + `iosSimulatorArm64` (Apple silicon simulator)
- iOS 15.0 or later (Apple Pay subscriptions: iOS 16)
- Three SPM products: `HiPayCore` (headless), `HiPayCard` (UI) and `HiPayApplePay` (Apple Pay, opt-in), all resolved from the package below

!!! note "Why `HiPayCard` is not in the `.xcframework`"
    The `.xcframework` contains **only** the compiled Kotlin core (`HiPayPayments`). `HiPayCore` and
    `HiPayCard` are the Swift facade: Swift source shipped in the package, depending on the binary.
    They cannot live inside a KMP-compiled framework.

## Add the SDK

Add the SDK with Swift Package Manager. In Xcode, choose **File ▸ Add Package Dependencies…**, enter
`https://github.com/hipay/hipay-payments-sdk-ios`, choose **Up to Next Major Version** from
**1.3.0**, then add the **`HiPayCore`** and **`HiPayCard`** products to your target.

From a `Package.swift`:

```swift
dependencies: [
    .package(url: "https://github.com/hipay/hipay-payments-sdk-ios.git", from: "1.3.0")
],
targets: [
    .target(name: "YourApp", dependencies: [
        .product(name: "HiPayCore", package: "hipay-payments-sdk-ios"),
        .product(name: "HiPayCard", package: "hipay-payments-sdk-ios"),
    ])
]
```

SwiftPM downloads the compiled `HiPayPayments.xcframework` from the release assets and verifies it
against the checksum recorded in the tag's manifest, so a tampered binary fails to resolve.

## Accepted card networks

Your HiPay account decides which card networks the component accepts. As soon as the view appears,
the component asks your account which card products it is contracted for, and only offers those. You
do not configure this, and you cannot widen it: the optional `allowedNetworks` you pass **narrows**
that set.

```swift
let controller = HiPayCardEntryController(
    configuration: configuration,
    // Optional. Narrows what the account already accepts, never widens it.
    allowedNetworks: [.visa, .mastercard],
    // Optional (default "EUR"). A contract can differ per currency, so pass the currency the
    // order will be created in.
    currency: "EUR"
)
```

For a card the account does not accept, the payer sees no brand icon, the inline
"Card type not allowed" message once the network is known, and a blocked pay button (`canPay` false).

Two behaviours to know:

- **No brand icon is shown while the first answer is in flight.** At that moment the SDK does not yet
  know whether the detected network can be offered.
- **If the query fails** (device offline, gateway unreachable), no restriction is applied: the
  locally detected icon is shown and no network is refused. This is deliberate, so that a network
  error never makes the payment form unusable. If the restriction seems to have no effect, first
  check that the device can reach the gateway.

## Styling

`HiPayCardTheme` bridges the shared `HiPayCardEntryStyle` into Swift. Start from `.hipayDefault`
and override individual properties. Kotlin default arguments are not exported to Swift, so you build
the theme by mutation; the setters validate bounds immediately:

```swift
var theme = HiPayCardTheme.hipayDefault
theme.iconColor = Color(red: 0.38, green: 0, blue: 0.93)
theme.cornerRadius = 12
theme.fieldSpacing = 8          // gap between fields; leave it for this platform's own spacing
HiPayCardEntryView(controller: controller, theme: theme)
```

!!! note "Upgrading to 1.2.0"
    `HiPayCardEntryStyle` gained `fieldSpacing`, and Kotlin default arguments are not exported, so a
    `HiPayCardEntryStyle(...)` built **directly in Swift** must now pass `fieldSpacing: nil` (or a
    value). Building the theme by mutation, as above, needs no change, which is why it is the
    recommended approach.

A custom placeholder color applies from iOS 17 (iOS 15 and 16 keep the system gray). The default
theme follows the host's light or dark appearance on its own, because its colors are the system's
semantic ones. A theme you build from a `HiPayCardEntryStyle` keeps exactly the colors you gave it in
both appearances; adapting them is then up to you.

## Localization

The component follows the device language (fr/en/it; English fallback). The strings ship in the
`HiPayCard` resource bundle. The **recommended** way to force a language is SDK-wide, with
`HiPaySettings` on the configuration:

```swift
let settings = HiPaySettings(localeOverride: nil)   // the same shared type as Android/CMP
let config = HiPayConfiguration(username: user, password: pass, environment: .stage, settings: settings)
settings.setLocaleOverride(Locale(identifier: "fr"))   // live, case-insensitive; nil = follow device
```

`HiPaySettings` is the **same shared type on all platforms** (Android, CMP, iOS) and is observable:
changing the locale re-localizes every card live, with no re-init.

There is no per-view `localeOverride` parameter on iOS. Instead, you can set the
`HiPayCardStrings.localeOverride` static global once before presenting. It wins over `HiPaySettings`:

```swift
HiPayCardStrings.localeOverride = Locale(identifier: "fr")
```

## Crash reports and symbols

`HiPayPayments.xcframework` ships a `.dSYM` next to the framework in every slice. Xcode embeds and
signs the framework, and places its `.dSYM` in the `dSYMs/` folder of your archive, next to your own.

**There is nothing to do.** The usual upload paths (Crashlytics' `upload-symbols`, Sentry's Fastlane
action, a build phase) take the whole folder, so the SDK's symbols are uploaded with yours. Keep the
archive: a report cannot be symbolicated without the `.dSYM` of the exact build the payer was running.

An SDK frame reads `kfun:com.hipay.card.…`, sometimes suffixed `COROUTINE$0` or `#internal`. This
is the normal shape of a Kotlin/Native symbol, not a corrupted trace.

To report a crash inside the SDK, open an [issue](https://github.com/hipay/hipay-payments-sdk-kmp/issues)
with the crash report (symbolicated if you have it, the raw `.ips` otherwise) and the SDK version.
HiPay archives a `.dSYM` per published version and symbolicates its own frames from it. Your
application's `.dSYM` is never needed and must not be sent. The SDK embeds no crash reporter and
collects nothing on its own.

## Notes

- **Accessibility**: see [Accessibility](accessibility.md).
- **Privacy**: card data and payment journey reports leave the device and must be declared when you
  publish. See [Privacy and store declarations](privacy.md).
- **PCI**: the raw PAN never leaves the controller. `pay()` keeps the card token inside; `authorize()`
  returns it in memory for your backend: never persist or log it, nor any card data.
- **Facade only**: integrate through `HiPayCore` and `HiPayCard`. Do not `import HiPayPayments` (the
  raw KMP framework) directly.
