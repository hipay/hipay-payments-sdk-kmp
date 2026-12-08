# Android advanced integration

This page covers the headless core, transaction lookup and manual 3DS confirmation, for integrations that do not use the turnkey card component flow.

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

Use this only if you set `autoPresent3DS = false` or use the headless `GatewayClient`. The core never
opens a browser: when `tx.state` is `FORWARDING`, your app opens `tx.forwardUrl` itself (for example
in a Custom Tab). Register the redirect scheme as in
[3DS presentation](android-integration.md#3ds-presentation), then confirm the outcome yourself with
the reference you captured before 3DS:

```kotlin
import com.hipay.core.callback.CallbackUrlParser
import com.hipay.core.gateway.GatewayClient

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    val uri = intent.data ?: return
    val cb = CallbackUrlParser.parse(uri.toString())              // orderId, status, queryParams
    val reference = capturedReference ?: cb.queryParams["reference"]   // prefer the captured one
    lifecycleScope.launch {
        val tx = GatewayClient(config).getTransaction(reference!!, signature) // authoritative outcome
        // render COMPLETED / PENDING / DECLINED
    }
}
```

The outcome is always confirmed with the server; never trust the redirect parameters as the result.
