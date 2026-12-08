# Compose Multiplatform advanced integration

This page covers the headless core, transaction lookup and manual 3DS confirmation from shared Kotlin code.

## Headless core

--8<-- "docs/reference/snippets/headless-core.md"

## Transaction lookup

Read a transaction's authoritative state from the gateway, by HiPay transaction reference or by your
own order id:

```kotlin
import com.hipay.core.gateway.GatewayClient

val gateway = GatewayClient(config)
val tx = gateway.getTransaction(reference, signature)                // by HiPay transaction reference
val sameTx = gateway.getTransactionByOrderId(orderId, signature)     // by your own order id
```

Both calls suspend and throw `HiPayException` on failure. When several attempts exist for one order
id, the first one returned is used.

An account that signs its orders refuses an unsigned read with `401`, so pass the HS signature your
backend computed for that order.

## Manual 3DS confirmation

The headless core never opens a browser: `forwardUrl` is exposed as **data**. When `tx.state` is
`FORWARDING`, your app opens `tx.forwardUrl` itself (Custom Tab on Android,
`SFSafariViewController` on iOS), then confirms the outcome on the return deep link with the
reference captured before 3DS:

```kotlin
import com.hipay.core.callback.CallbackUrlParser

// On the return deep link:
val cb = CallbackUrlParser.parse(returnUrl)               // orderId, status, queryParams
val reference = capturedReference ?: cb.queryParams["reference"]   // prefer the captured one
val finalTx = gateway.getTransaction(reference!!, signature) // authoritative outcome
```

The outcome is always confirmed with the server; never trust the redirect parameters as the result.
