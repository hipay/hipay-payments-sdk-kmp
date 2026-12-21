# Testing on stage

This page gives a local signature helper per platform, so you can run a first end-to-end payment on the stage environment before your backend computes signatures. Use it on stage only. In the integration samples, call `StageSignature.compute(...)` in place of `signatureFromYourBackend(...)`. The signature rule itself is described in [Order signature](order-signature.md).

## Android

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase inside an app, and the SDK never computes signatures. The helper below exists **only**
    so you can get a first end-to-end **stage** payment working from copy-paste, before wiring your
    backend. Delete it before release.

!!! warning "Sign with SHA-1 and the formatted amount"
    **The signature is always SHA-1**, whatever hashing algorithm your account is set to, and it signs
    the amount formatted like `number_format(amount, 2)` (`"1200"` → `"1,200.00"`): see
    [Order signature](order-signature.md). `orderId` and `currency` must equal what you pass to
    `pay(...)`. This is the SDK's HS auth (`Authorization: HS base64(username:signature)`): a wrong
    signature fails authentication (HTTP 401).

```kotlin
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.Locale

// ⚠️ STAGE / TEST ONLY — replace with a backend call for production.
object StageSignature {
    // HiPay Console (stage), Old interface > Integration > Security Settings > secret passphrase.
    private const val PASSPHRASE = "<your-stage-passphrase>"

    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    fun compute(orderId: String, amount: String, currency: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest((orderId + signedAmount(amount) + currency + PASSPHRASE).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // The gateway signs the amount like number_format(amount, 2): "1200" → "1,200.00".
    private fun signedAmount(amount: String): String =
        "%,.2f".format(Locale.US, BigDecimal(amount).setScale(2, RoundingMode.HALF_UP))
}
```

## iOS

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase inside an app, and the SDK never computes signatures. The helper below exists **only**
    so you can get a first end-to-end **stage** payment from copy-paste, before wiring your backend.
    Delete it before release.

!!! warning "Sign with SHA-1 and the formatted amount"
    **The signature is always SHA-1**, whatever hashing algorithm your account is set to, and it signs
    the amount formatted like `number_format(amount, 2)` (`"1200"` → `"1,200.00"`): see
    [Order signature](order-signature.md). `orderId` and `currency` must equal what you pass to
    `pay(...)`. This is the SDK's HS auth (`Authorization: HS base64(username:signature)`): a wrong
    signature fails authentication (HTTP 401).

```swift
import CryptoKit
import Foundation

// ⚠️ STAGE / TEST ONLY — replace with a backend call for production.
enum StageSignature {
    // HiPay Console (stage), Old interface > Integration > Security Settings > secret passphrase.
    private static let passphrase = "<your-stage-passphrase>"

    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    static func compute(orderId: String, amount: String, currency: String) -> String {
        let input = orderId + signedAmount(amount) + currency + passphrase
        return Insecure.SHA1.hash(data: Data(input.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    // The gateway signs the amount like number_format(amount, 2): "1200" → "1,200.00".
    private static func signedAmount(_ amount: String) -> String {
        let f = NumberFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.numberStyle = .decimal
        f.groupingSeparator = ","; f.groupingSize = 3; f.usesGroupingSeparator = true
        f.decimalSeparator = "."
        f.minimumFractionDigits = 2; f.maximumFractionDigits = 2
        f.roundingMode = .halfUp
        return f.string(from: NSDecimalNumber(string: amount)) ?? amount
    }
}
```

## Compose Multiplatform

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase, and the SDK never computes it. For a first **stage** test from `commonMain`, an
    `expect`/`actual` helper computes SHA-1 per target (`MessageDigest` on Android, `CC_SHA1` on iOS).
    Delete it before release.

!!! warning "Sign with SHA-1 and the formatted amount"
    **The signature is always SHA-1**, whatever hashing algorithm your account is set to, and it signs
    the amount formatted like `number_format(amount, 2)` (`"1200"` → `"1,200.00"`): see
    [Order signature](order-signature.md). `orderId` and `currency` must equal what you pass to
    `pay(...)`. This is the SDK's HS auth (`Authorization: HS base64(username:signature)`): a wrong
    signature fails authentication (HTTP 401). The helper below covers amounts with up to 2 decimals;
    your backend applies the full rule.

```kotlin
// commonMain
internal expect fun sha1Hex(input: String): String

// ⚠️ STAGE / TEST ONLY
object StageSignature {
    private const val PASSPHRASE = "<your-stage-passphrase>"   // HiPay Console (stage), Old interface > Integration > Security Settings
    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    fun compute(orderId: String, amount: String, currency: String): String =
        sha1Hex(orderId + signedAmount(amount) + currency + PASSPHRASE)

    // number_format(amount, 2) for an amount with up to 2 decimals: "1200" → "1,200.00".
    private fun signedAmount(amount: String): String {
        val units = amount.substringBefore('.')
        val cents = amount.substringAfter('.', "").padEnd(2, '0')
        return units.reversed().chunked(3).joinToString(",").reversed() + "." + cents
    }
}
```

```kotlin
// androidMain
import java.security.MessageDigest
internal actual fun sha1Hex(input: String): String =
    MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
```

```kotlin
// iosMain
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
import kotlinx.cinterop.*
import platform.CoreCrypto.CC_SHA1
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH

internal actual fun sha1Hex(input: String): String {
    val bytes = input.encodeToByteArray()
    val out = UByteArray(CC_SHA1_DIGEST_LENGTH)
    bytes.usePinned { b -> out.usePinned { d ->
        CC_SHA1(b.addressOf(0), bytes.size.convert(), d.addressOf(0))
    } }
    return out.joinToString("") { it.toString(16).padStart(2, '0') }
}
```
