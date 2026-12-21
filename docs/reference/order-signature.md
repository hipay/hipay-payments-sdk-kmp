# Order signature (backend)

Every order the SDK places carries a signature that your **backend** computes with your account's
secret passphrase. The SDK never computes it, and the passphrase never reaches the app.

## The rule

```
signature = lowercase hex( SHA-1( orderId + signedAmount + currency + passphrase ) )
```

- **SHA-1**, whatever hashing algorithm your account is set to: another algorithm is refused with
  HTTP 401, `1000001 Invalid Signature`. Your account's hashing setting applies to the signatures
  HiPay sends you (notifications, redirects: see
  [Signature verification](https://docs.hipay.com/references/api/signature-verification)), never to
  this order signature.
- `orderId` and `currency` exactly as sent with the order.
- `passphrase`: HiPay Console, _"Old interface > Integration > Security Settings"_, secret passphrase.
- **`signedAmount` is the amount formatted like PHP `number_format(amount, 2)`, whatever the
  currency:** rounded half-up to 2 decimals, a dot as decimal separator, a comma between thousands.

The app still sends the amount with the currency's ISO 4217 decimals (`1200` in JPY, `12.345` in
TND); only the signed string uses the format above.

| Amount sent | Currency | `signedAmount` |
|---|---|---|
| `9.99` | EUR | `9.99` |
| `1200.00` | EUR | `1,200.00` |
| `1200` | JPY | `1,200.00` |
| `12.345` | TND | `12.35` |
| `1234567.89` | EUR | `1,234,567.89` |

## Examples

PHP:

```php
$signature = sha1($orderId . number_format($amount, 2) . $currency . $passphrase);
```

Python:

```python
from decimal import Decimal, ROUND_HALF_UP
import hashlib

def signed_amount(amount: str) -> str:
    return "{:,.2f}".format(Decimal(amount).quantize(Decimal("0.01"), ROUND_HALF_UP))

def signature(order_id: str, amount: str, currency: str, passphrase: str) -> str:
    message = order_id + signed_amount(amount) + currency + passphrase
    return hashlib.sha1(message.encode("utf-8")).hexdigest()
```

Java / Kotlin (JVM):

```kotlin
fun signedAmount(amount: String): String =
    "%,.2f".format(Locale.US, BigDecimal(amount).setScale(2, RoundingMode.HALF_UP))
```
