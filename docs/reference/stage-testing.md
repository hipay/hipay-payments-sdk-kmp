# Testing on stage

This page gives a local signature helper per platform, so you can run a first end-to-end payment on
the stage environment before your backend computes signatures. Use it on stage only.
In the integration samples, call `StageSignature.compute(...)` in place of
`signatureFromYourBackend(...)`.

## Android

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase inside an app, and the SDK never computes signatures. The helper below exists **only**
    so you can get a first end-to-end **stage** payment working from copy-paste, before wiring your
    backend. Delete it before release.

!!! warning "Match your account's hash algorithm"
    **The hash algorithm must match your HiPay account** (Stage ▸ Integration ▸ Security ▸ signature
    algorithm): this helper uses **SHA-1**. If your account is set to SHA-256/512 the request is
    rejected (HTTP 401), so change `"SHA-1"` accordingly. The signed string must also **exactly** equal
    the `orderId` / `amount` / `currency` you pass to `pay(...)` (e.g. amount `"10.00"`, not `"10"`).
    This is the SDK's HS auth (`Authorization: HS base64(username:signature)`): the signature replaces
    the password on the wire, so a wrong algorithm fails authentication.

```kotlin
import java.security.MessageDigest

// ⚠️ STAGE / TEST ONLY — replace with a backend call for production.
object StageSignature {
    // HiPay Stage account ▸ Integration ▸ Security ▸ "Secret passphrase".
    private const val PASSPHRASE = "<your-stage-passphrase>"

    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    fun compute(orderId: String, amount: String, currency: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest((orderId + amount + currency + PASSPHRASE).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
```

## iOS

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase inside an app, and the SDK never computes signatures. The helper below exists **only**
    so you can get a first end-to-end **stage** payment from copy-paste, before wiring your backend.
    Delete it before release.

!!! warning "Match your account's hash algorithm"
    **The hash algorithm must match your HiPay account** (Stage ▸ Integration ▸ Security ▸ signature
    algorithm): this helper uses **SHA-1**. If your account is set to SHA-256/512 the request is
    rejected (HTTP 401), so swap `Insecure.SHA1` for `SHA256`/`SHA512` accordingly. The signed string
    must also **exactly** equal the `orderId` / `amount` / `currency` you pass to `pay(...)` (e.g.
    amount `"10.00"`, not `"10"`). This is the SDK's HS auth (`Authorization: HS base64(username:signature)`):
    the signature replaces the password on the wire, so a wrong algorithm fails authentication.

```swift
import CryptoKit
import Foundation

// ⚠️ STAGE / TEST ONLY — replace with a backend call for production.
enum StageSignature {
    // HiPay Stage account ▸ Integration ▸ Security ▸ "Secret passphrase".
    private static let passphrase = "<your-stage-passphrase>"

    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    static func compute(orderId: String, amount: String, currency: String) -> String {
        let input = orderId + amount + currency + passphrase
        return Insecure.SHA1.hash(data: Data(input.utf8)).map { String(format: "%02x", $0) }.joined()
    }
}
```

## Compose Multiplatform

!!! warning "Compute the signature on your backend in production"
    **The HS signature MUST be computed on your backend in production.** Never ship the stage
    passphrase, and the SDK never computes it. For a first **stage** test from `commonMain`, an
    `expect`/`actual` helper computes SHA-1 per target (`MessageDigest` on Android, `CC_SHA1` on iOS).
    Delete it before release.

!!! warning "Match your account's hash algorithm"
    **The hash algorithm must match your HiPay account** (Stage ▸ Integration ▸ Security ▸ signature
    algorithm): this helper uses **SHA-1**. If your account is set to SHA-256/512 the request is
    rejected (HTTP 401), so change both `actual`s accordingly. The signed string must also **exactly**
    equal the `orderId` / `amount` / `currency` you pass to `pay(...)` (e.g. amount `"10.00"`). This is
    the SDK's HS auth (`Authorization: HS base64(username:signature)`): the signature replaces the
    password on the wire, so a wrong algorithm fails authentication.

```kotlin
// commonMain
internal expect fun sha1Hex(input: String): String

// ⚠️ STAGE / TEST ONLY
object StageSignature {
    private const val PASSPHRASE = "<your-stage-passphrase>"   // Stage ▸ Integration ▸ Security
    // HiPay HS scheme: SHA-1(orderId + amount + currency + passphrase), lowercase hex.
    fun compute(orderId: String, amount: String, currency: String): String =
        sha1Hex(orderId + amount + currency + PASSPHRASE)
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
