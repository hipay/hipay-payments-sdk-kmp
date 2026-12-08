If you do not want the SDK card UI, because you build your own UI or drive payments from shared
logic, use the **headless core** directly. It has **no UI** and never opens a browser: the order
returns `forwardUrl` as **data**, and you present and confirm 3DS yourself. The SDK card UIs are
built on this core, so you can always use it for full control.

Add the headless artifact instead of, or alongside, the card UI:

```kotlin
// Android: app/build.gradle.kts dependencies { }
// Compose Multiplatform: commonMain.dependencies { }
implementation("com.hipay.payments:core:1.2.0")
implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
```

```kotlin { .expandable }
import com.hipay.core.HiPayConfig
import com.hipay.core.Environment
import com.hipay.card.CardTokenizer
import com.hipay.core.gateway.GatewayClient
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.TransactionState

val config = HiPayConfig(username = "…", password = "…", environment = Environment.STAGE)
val tokenizer = CardTokenizer(config)   // the host owns these (no singleton/DI)
val gateway = GatewayClient(config)

suspend fun pay(): TransactionState {
    val token = tokenizer.generateToken(
        cardNumber = "…", expiryMonth = "12", expiryYear = "2030",
        holder = "…", cvc = "…", multiUse = false,
    )                                       // PAN → Secure Vault token (never persisted)
    // HS signature computed by your backend. For a first stage test, see Testing on stage.
    val signature = signatureFromYourBackend("ORD-1", "10.00", "EUR")
    val tx = gateway.requestNewOrder(
        OrderRequest(
            orderId = "ORD-1", paymentProduct = "visa", amount = "10.00",
            description = "Order ORD-1",
            acceptUrl = "myapp://hipay-payments/gateway/orders/ORD-1/accept",
            declineUrl = "myapp://hipay-payments/gateway/orders/ORD-1/decline",
            pendingUrl = "myapp://hipay-payments/gateway/orders/ORD-1/pending",
            exceptionUrl = "myapp://hipay-payments/gateway/orders/ORD-1/exception",
            cancelUrl = "myapp://hipay-payments/gateway/orders/ORD-1/cancel",
            cardToken = token.token,
        ),
        signature = signature,
    )
    // Keep tx.transactionReference before 3DS: it is what you confirm the outcome with.
    return tx.state
}
```

To compute a signature locally for a first test, see [Testing on stage](stage-testing.md).

### Card-on-file enrolment

**Enrolling a card on file takes two parameters, and they go to different APIs.** The example above
is a one-shot payment: `multiUse = false`, no `oneClick`. To let the payer pay with the same card
later, set both:

- `multiUse = true` on `generateToken(...)`: the Secure Vault returns a reusable token. This
  describes the **token**.
- `oneClick = true` on the `OrderRequest`: this describes the **order**. The gateway expects it on
  the enrolling order and on every later payment made with the token.

If you send only the first, an order carrying a reusable token is classified on the token alone,
which can surface as a recurring payment. Neither parameter makes the transaction recurring: a
recurring (merchant-initiated) payment is declared with `recurring_payment` and `eci = 9`, and the
SDK sends neither. `eci` stays 7.

### Authorization without the card component

`operation = Operation.AUTHORIZATION` on the `OrderRequest` places an `Authorization` that your
backend captures or cancels. Nothing follows it automatically: your backend reconciles by `orderId`.
See [Authorization and capture](authorization-and-capture.md).
