# Android configuration

The Android SDK provides a native Jetpack Compose card-entry component and a headless payment core, both used directly from Kotlin with no facade. `pay()` presents the 3DS challenge itself through Custom Tabs, which needs `androidx.browser` and an `intent-filter`. See [3DS presentation](android-integration.md#3ds-presentation).

## Requirements

- Kotlin **2.2.20**, AGP **8.13.0**, Gradle **8.14.3**, Compose BOM **2025.06.01**
- `minSdk 24`, `compileSdk 36`; `android.useAndroidX=true`
- Two artifacts on Maven Central: `com.hipay.payments:core` (headless) and
  `com.hipay.payments:card` (Compose UI, which api-exposes the core)

## Add the SDK

```kotlin
// settings.gradle.kts: mavenCentral() is usually already there
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
}

// app/build.gradle.kts
dependencies {
    implementation("com.hipay.payments:card:1.3.0")
}
```

This single line is enough. The POM pulls the headless core, Ktor, Compose UI/Foundation/Material 3,
`androidx.browser` (3DS Custom Tabs) and DataStore transitively. Add
`com.hipay.payments:core:1.3.0` on its own only if you want the headless core without the UI.

## Accepted card networks

Your HiPay account decides which card networks the component accepts. As soon as the component
appears on screen, it asks your account which card products it is contracted for, and only offers
those. You do not configure this, and you cannot widen it: the optional `allowedNetworks` you pass
**narrows** that set.

```kotlin
val controller = HiPayCardEntryController(
    config,
    // Optional. Narrows what the account already accepts, never widens it.
    allowedNetworks = listOf(HiPayCardNetwork.VISA, HiPayCardNetwork.MASTERCARD),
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

## Styling

`HiPayCardEntryStyle` is a shared contract: ARGB `Long` colors (`0xAARRGGBB`), `Float` metrics, font
enums (`fontFamily` reserved = system font). It is validated at construction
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
HiPayCardEntry(controller = controller, style = style)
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

The component follows the device locale (fr/en/it; English fallback). The strings ship in the card
module's `strings.xml`. Set the display language once for the whole SDK with `HiPaySettings` on the
config:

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

The SDK ships unobfuscated, so your own R8 pass renames its classes along with yours. **Your**
`mapping.txt` is the only file that can deobfuscate a stack trace; HiPay holds nothing for your
build. Keep the mapping of every release you ship, and upload it to your crash tool as usual.

To report a crash inside the SDK, deobfuscate it first, then open an
[issue](https://github.com/hipay/hipay-payments-sdk-kmp/issues) with the readable stack trace and
the SDK version. Send the trace, not your `mapping.txt`. The SDK embeds no crash reporter and collects
nothing on its own.

SDK frames are under the `com.hipay` package. The SDK ships no consumer R8 rules and needs none: the
one class that must be kept, `HiPayInitProvider`, is kept from the merged manifest.

## Notes

- **Accessibility**: see [Accessibility](accessibility.md).
- **Privacy**: card data and payment journey reports leave the device and must be declared when you
  publish. See [Privacy and store declarations](privacy.md).
- **PCI**: the raw PAN never leaves the controller. `pay()` keeps the card token inside; `authorize()`
  returns it in memory for your backend: never persist or log it, nor any card data.
- **Merged manifest**: the card module declares one `ContentProvider`,
  `com.hipay.card.HiPayInitProvider` (authority `${applicationId}.hipaycardinit`, not exported). It
  captures the application context the secure stores need and does nothing else: no work, no I/O,
  never queried. The authority comes from your `applicationId`, so build variants and other apps
  never collide, and R8 keeps the class from the merged manifest with no rule of yours.
  You can remove it if your startup budget requires it:
  ```xml
  <provider android:name="com.hipay.card.HiPayInitProvider"
            android:authorities="${applicationId}.hipaycardinit"
            tools:node="remove" />
  ```
  In that case nothing is recorded for recovery until `HiPayCardEntry` has been rendered once, and a
  payment that saves a card throws until then. Call `controller.bindPresentationContext(context)`
  yourself to restore both.
- **Multi-process apps**: the provider runs in your default process, so a payment screen running in
  another process has no application context until `HiPayCardEntry` renders there. The saved-card
  store is single-process anyway: a Preferences DataStore must not be opened from two processes.
- **Testing**: instrumented Compose UI tests must run on an **API ≤ 35** emulator (Compose ui-test
  1.8.3 does not attach on API 37). Your own app runs on any supported API.
