# Compose Multiplatform configuration

Add the **shared Compose Multiplatform card UI** to your KMP app: one `@Composable HiPayCardEntry` from `commonMain` renders the HiPay card-entry component on **Android and iOS**. The raw PAN never leaves the controller; `pay()` keeps the card token inside, `authorize()` returns it in memory for your backend (PCI). Your app owns the Pay button and calls `pay(...)`, which presents the 3DS challenge and returns the final transaction.

!!! tip "Building your own UI"
    To build your own UI or drive payments from shared logic, use the headless core. See
    [Headless core](cmp-advanced-integration.md#headless-core).

## Requirements

- Kotlin **2.2.20**, AGP **8.13.0**, Gradle **8.14.3**; targets `androidTarget`, `iosArm64`, `iosSimulatorArm64`.
- iOS 15.0 or later (Apple Pay subscriptions: iOS 16).
- The Compose Multiplatform plugin and runtime your app already uses for shared UI.
- One artifact, resolved per target through Gradle Module Metadata:
  **`com.hipay.payments:card-cmp`**, the Compose Multiplatform card-entry UI
  (`@Composable HiPayCardEntry` + `HiPayCardController`), shared by Android **and** iOS. It **brings
  the headless core transitively**, so it is the only dependency you add for the UI integration.

## Add the SDK

Add the dependency to `commonMain`:

```kotlin
// settings.gradle.kts: mavenCentral() is usually already there
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}

// build.gradle.kts (your KMP/CMP module)
kotlin {
    androidTarget(); iosArm64(); iosSimulatorArm64()
    sourceSets {
        commonMain.dependencies {
            implementation("com.hipay.payments:card-cmp:1.3.0")   // card UI (+ core, transitively)
            // Needed to LAUNCH the suspend API (coroutines are `implementation` in the SDK).
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
        }
    }
}
```

## Accepted card networks

Your HiPay account decides which card networks the component accepts. As soon as the component is
composed, it asks your account which card products it is contracted for, and only offers those. You
do not configure this, and you cannot widen it: the optional `allowedNetworks` list you pass
**narrows** that set.

```kotlin
val controller = HiPayCardController(
    config,
    // Optional. Narrows what the account already accepts, never widens it.
    allowedNetworks = listOf(CardNetwork.VISA, CardNetwork.MASTERCARD),
    // Optional (default "EUR"). A contract can differ per currency, so pass the currency the
    // order will be created in.
    currency = "EUR",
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

!!! note "Headless `AllowedNetworks`"
    The `allowed` parameter of `AllowedNetworks` is nullable: `null` means "no restriction", an
    **empty** list means "authorizes nothing". The two used to be the same value, which let a
    component accept networks its account could not process.

## Styling

`HiPayCardEntryStyle` is a shared contract from `commonMain`: ARGB `Long` colors (`0xAARRGGBB`),
`Float` metrics, font enums (`fontFamily` reserved = system font). It is validated at construction
(`IllegalArgumentException` on out-of-range values). Omit `style` for `hipayDefault`.

```kotlin
val style = HiPayCardEntryStyle(
    textColor = 0xFF1A1A1A,
    iconColor = 0xFF6200EE,
    borderColor = 0xFFBDBDBD,
    borderWidth = 1f,
    cornerRadius = 12f,
    backgroundColor = 0xFFFFFFFF,
    fieldHeight = 42f,      // a MINIMUM (heightIn); grows under large font scales
    fieldSpacing = 8f,      // gap between fields; omit to keep this platform's own spacing
)
HiPayCardEntry(controller = controller, style = style)   // shared expect/actual, Android + iOS
```

**Light and dark appearances are handled for you, as long as you do not override the colors.** Omit
`style` (or pass `HiPayCardEntryStyle.hipayDefault`) and the component derives its palette from your
`MaterialTheme.colorScheme`, so it follows the system appearance with nothing to wire. If you pass
your own colors, they are used as is in both appearances, and adapting them per theme is up to you.
The non-color metrics (font size, border width, corner radius, field height) always come from the
shared contract, so the geometry stays identical across platforms.

**Your colors have no layout constraints.** The field label floats to a position above the field's
border rather than onto it, so it never overlaps both the field and your screen. As a result:

- `backgroundColor` can be any color, contrasting with your screen or not. The derived default uses
  your scheme's `surfaceContainerHighest` so the field reads as an input area.
- `placeholderColor`, which is the label color, must contrast with **your** background while the
  label is floated, not with the field's fill.

The label animation respects the system "reduce motion" setting.

## Localization

The component follows the device locale (fr/en/it; English fallback). Set the display language once
for the whole SDK with `HiPaySettings` on the config:

```kotlin
val settings = HiPaySettings()
val config = HiPayConfig(user, pass, env, settings = settings)
settings.setLocaleOverride("fr")   // once for the whole SDK; live, case-insensitive; null = follow device
```

`HiPaySettings` is observable: changing the locale re-localizes every card live, with no re-init. A
per-component `localeOverride` still wins. To force a language on a single component:

```kotlin
HiPayCardEntry(controller = controller, localeOverride = "fr")
```

## Crash reports and symbols

With Compose Multiplatform the SDK is a Maven klib: it is compiled into **your** `Shared.framework`,
so its symbols live in **your** `.dSYM` and nowhere else. Keep the archive's `dSYMs/` folder and
upload it to your crash tool as usual. There is no separate HiPay symbol file to fetch, and HiPay
holds none for your build.

An SDK frame reads `kfun:com.hipay.…`, sometimes suffixed `COROUTINE$0` or `#internal`. Your own
shared Kotlin produces `kfun:` frames too; the `com.hipay` package prefix identifies the SDK's.
Neither shape is a corrupted trace.

To report a crash inside the SDK, symbolicate it first, then open an
[issue](https://github.com/hipay/hipay-payments-sdk-kmp/issues) with the symbolicated frames and
the SDK version. Send the trace, not your `.dSYM`. The SDK embeds no crash reporter and collects
nothing on its own.

## Notes

- **Accessibility**: the shared card UI has the same accessibility behaviours as the native
  components. See [Accessibility](accessibility.md).
- **Privacy**: card data and payment journey reports leave the device and must be declared when you
  publish. See [Privacy and store declarations](privacy.md).
- **PCI**: the raw PAN never leaves the controller; never log card data.
- **Signature**: `controller.pay(…, signature)` takes an HS signature computed by your backend; the
  SDK never computes it. For a first stage test, see [Testing on stage](stage-testing.md).
- **Version**: `1.3.0`. Use the same version number as the iOS SPM tag and the Android artifacts
  (single-version policy across platforms).
