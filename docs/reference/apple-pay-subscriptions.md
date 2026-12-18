# Apple Pay subscriptions

Enrol a customer in a subscription with Apple Pay, natively in Swift or from Compose Multiplatform. The Apple Pay sheet shows the subscription terms, and the SDK returns a reusable token your backend charges the next instalments with. This page assumes Apple Pay already works in your app: see [Apple Pay](apple-pay.md).

## Two modes

| Mode | Swift | Compose Multiplatform | First payment | Plans |
|---|---|---|---|---|
| Enrol and pay | `paySubscription` | `runApplePaySubscription` | Placed by the SDK, a Sale | `simple`, `bounded` starting now |
| Enrol without payment | `tokenizeSubscription` | `runApplePaySubscriptionTokenOnly` | Placed by your backend | Any plan |

Both return a **mandate**: the reusable token and the schedule the sheet showed. Your backend charges every next instalment with it.

## Requirements and availability

- **iOS 16 or later.** In Swift, both methods are `@available(iOS 16.0, *)`. Compose Multiplatform has no pre-check: on iOS 15 the call throws a `HiPayException` with code `VALIDATION`, so check the OS version in your iOS code or handle that error.
- **Android:** unsupported. Both functions throw `UnsupportedOperationException`: gate on `hiPayApplePaySupported()`.
- **Same setup as a payment:** Merchant ID, certificate and configuration, see [Apple Pay](apple-pay.md). Show the button only when the availability check says so. The `subscribe` button type ("Subscribe with") suits these flows.
- **`referenceDate`:** today's date as your backend states it, `YYYY-MM-DD`. The trial end and the date checks follow it, never the device clock.

## Describe the terms

You describe the contract; the SDK checks it before the sheet opens and computes only the trial end and the total due today.

| Plan | Swift | Kotlin | Expected inputs | Due today |
|---|---|---|---|---|
| Simple | `.simple` | `RecurringPlan.SIMPLE` | No start, no end, no trial | The regular amount |
| Bounded | `.bounded` | `RecurringPlan.BOUNDED` | An end; an optional start after today; no trial | The regular amount, 0 with a start |
| Deferred | `.deferred` | `RecurringPlan.DEFERRED` | A start after today; no end, no trial | 0 |
| Trial | `.trial` | `RecurringPlan.TRIAL` | A trial; no start (the SDK computes it); an optional end | The trial amount |

The terms:

- `paymentDescription`: what the subscription is, shown on the sheet.
- `regularBilling`: the instalment, `amount` every `intervalCount` `interval`s (`day`, `week`, `month`, `year`), with a `label`, and `startDate` and `endDate` when the plan takes them.
- `trialBilling`: the trial, from today for `intervalCount` `interval`s. Its `amount` covers the whole trial, once; `"0"` for a free trial. The regular billing starts when it ends.
- `managementURL`: the page where the customer manages or cancels the subscription.
- `tokenNotificationURL`: your server endpoint Apple notifies of changes to the merchant token. Mandatory.
- `billingAgreement`: optional text of the agreement, up to 500 characters.

Formats:

- **Amounts** are decimal strings with at most the currency's ISO 4217 decimals: `"9.99"` or `"10"` in EUR, `"1200"` in JPY. More decimals are refused, never rounded. The regular amount must be greater than zero.
- **Dates** are `YYYY-MM-DD` Gregorian days. In Swift, pass `nil` for a date the plan does not take, never an empty string.
- **URLs** are `https` strings with a host.

`endDate` is the end of the subscription, **excluded**: the last payment falls one interval before it. Twelve monthly payments from 2027-01-15 end on 2028-01-15, and the sheet reads 12 months. It must be at least one interval after the start.

An input the plan does not expect is refused, not ignored. Each failed check throws a validation error naming the parameter, before the sheet opens.

## Enrol and pay

The SDK presents the sheet, gets a reusable token and places the first payment for `order`. `order.amount` must equal the total due today, the regular amount, in the order format: exactly the currency's decimals, so a regular amount of `"10"` is paid with an `order.amount` of `"10.00"` in EUR. A currency with 3 decimals is refused in this mode: use [enrolment without payment](#enrol-without-payment).

=== "Swift"

    ```swift { .expandable }
    let terms = HiPayRecurringTerms(
        plan: .simple,
        paymentDescription: "Premium membership",
        regularBilling: HiPayRecurringBilling(
            label: "Premium", amount: "9.99", interval: .month, intervalCount: 1
        ),
        managementURL: "https://www.example.com/account/subscription",
        tokenNotificationURL: "https://your-backend.example/apple-pay/token-notification"
    )
    let outcome = try await HiPayApplePayPayment.paySubscription(
        configuration: hipayConfiguration,
        applePay: applePay,
        order: HiPayApplePayOrder(
            orderId: "SUB-123", amount: "9.99", currency: "EUR", countryCode: "FR",
            description: "Premium membership", redirectScheme: "yourscheme",
            signature: signature        // computed by your backend
        ),
        terms: terms,
        referenceDate: referenceDate    // "YYYY-MM-DD", from your backend
    )
    switch outcome {
    case let .accepted(transaction, mandate, amountDue, currency): break  // send the mandate to your backend
    case .declined:     break  // the issuer refused, no mandate
    case let .pending(orderId, _, mandate, _, _): break  // do not pay again, see below
    case .notCompleted: break  // abandoned challenge or gateway error, no mandate
    case .cancelled:    break  // the customer closed the sheet, not an error
    case .unknown:      break  // reconcile on the order id
    }
    ```

=== "Compose Multiplatform"

    ```kotlin { .expandable }
    val terms = RecurringTerms(
        plan = RecurringPlan.SIMPLE,
        paymentDescription = "Premium membership",
        regularBilling = RecurringBilling(
            label = "Premium", amount = "9.99",
            interval = RecurringInterval.MONTH, intervalCount = 1,
        ),
        trialBilling = null,
        managementURL = "https://www.example.com/account/subscription",
        tokenNotificationURL = "https://your-backend.example/apple-pay/token-notification",
    )
    val result = runApplePaySubscription(
        config = hipayConfig,
        applePayConfig = applePay,
        order = ApplePayOrder(
            orderId = "SUB-123", amount = "9.99", currency = "EUR", countryCode = "FR",
            description = "Premium membership", redirectScheme = "yourscheme",
            signature = signature,
        ),
        terms = terms,
        referenceDate = referenceDate,
    )
    when (result) {
        is ApplePaySubscriptionResult.Accepted -> { /* send result.mandate to your backend */ }
        is ApplePaySubscriptionResult.Declined -> { /* no mandate */ }
        is ApplePaySubscriptionResult.Pending -> { /* do not pay again, see below */ }
        is ApplePaySubscriptionResult.NotCompleted -> { /* no mandate */ }
        ApplePaySubscriptionResult.Cancelled -> { /* not an error */ }
    }
    ```

`accepted` and `pending` carry the mandate, and the amount due today and its currency as the sheet showed them. The first payment is signed like any order: see [Order signature](order-signature.md). An authentication step is handled as for a payment.

A `pending` result means the customer may have been charged. Do not pay again: your backend reconciles on `orderId` with the mandate. `transaction` is absent when the order response was lost.

Swift has one more case, `unknown`, for an outcome this version does not model. Never treat it as a success or a cancellation: reconcile on the order id.

## Enrol without payment

The SDK presents the sheet and returns the mandate. It places no order. Use it for any plan, and always for plans with nothing due today and for currencies with 3 decimals. The sheet shows the total due today in `currency`; `countryCode` is your merchant country.

=== "Swift"

    ```swift { .expandable }
    let terms = HiPayRecurringTerms(
        plan: .trial,
        paymentDescription: "Premium membership",
        regularBilling: HiPayRecurringBilling(
            label: "Premium", amount: "9.99", interval: .month, intervalCount: 1
        ),
        trialBilling: HiPayTrialBilling(
            label: "Free trial", amount: "0", interval: .month, intervalCount: 1
        ),
        managementURL: "https://www.example.com/account/subscription",
        tokenNotificationURL: "https://your-backend.example/apple-pay/token-notification"
    )
    let outcome = try await HiPayApplePayPayment.tokenizeSubscription(
        configuration: hipayConfiguration,
        applePay: applePay,
        terms: terms,
        referenceDate: referenceDate,
        currency: "EUR",
        countryCode: "FR"
    )
    switch outcome {
    case let .enrolled(mandate, amountDue, currency): break  // send the mandate to your backend now
    case .cancelled: break                                    // not an error
    case .unknown:   break                                    // treat it as no mandate
    }
    ```

=== "Compose Multiplatform"

    ```kotlin { .expandable }
    val terms = RecurringTerms(
        plan = RecurringPlan.TRIAL,
        paymentDescription = "Premium membership",
        regularBilling = RecurringBilling(
            label = "Premium", amount = "9.99",
            interval = RecurringInterval.MONTH, intervalCount = 1,
        ),
        trialBilling = TrialBilling(
            label = "Free trial", amount = "0",
            interval = RecurringInterval.MONTH, intervalCount = 1,
        ),
        managementURL = "https://www.example.com/account/subscription",
        tokenNotificationURL = "https://your-backend.example/apple-pay/token-notification",
    )
    val result = runApplePaySubscriptionTokenOnly(
        config = hipayConfig,
        applePayConfig = applePay,
        terms = terms,
        referenceDate = referenceDate,
        currency = "EUR",
        countryCode = "FR",
    )
    when (result) {
        is ApplePaySubscriptionTokenResult.Enrolled -> { /* send result.mandate to your backend now */ }
        ApplePaySubscriptionTokenResult.Cancelled -> { /* not an error */ }
    }
    ```

With a reference date of 2027-01-15, this trial ends and the regular billing starts on 2027-02-15.

## The mandate

Send the mandate to your backend as is. Never store or log the token in the app. Printing the mandate never shows the token.

| Field | Content |
|---|---|
| `token` | The reusable HiPay token the instalments are charged with |
| `brand` | The card brand |
| `domesticNetwork` | The domestic network of a co-badged card (`cb`, `bcmc`), when there is one |
| `paymentProduct` | The `payment_product` of the first payment and of every next instalment |
| `maskedPan` (Swift), `pan` (Kotlin) | The masked card number |
| `expiryMonth`, `expiryYear` | The card expiry |
| `transactionReference` | The first payment's reference; absent without a payment by the SDK, or when its response was lost |
| `regularStartDate` | The first regular instalment, `YYYY-MM-DD`: the trial end, your start date, or the enrolment day |
| `trialStartDate`, `trialEndDate` | The trial bounds, `YYYY-MM-DD`; absent without a trial |

Keep `paymentProduct` for every instalment: on a co-badged card, the other network may refuse them.

## Your backend afterwards

The SDK enrols the customer; your backend runs the subscription with its private credentials.

- **First payment, without payment mode:** your backend must place it right after the enrolment, with the mandate's `token` and `paymentProduct`, as a customer-initiated payment with `eci=7` and `recurring_payment=1`, as the SDK does for its own. A first payment placed days later can fail.
- **Next instalments:** merchant-initiated orders on the mandate's `token` and `paymentProduct`, from `regularStartDate`. See [Recurring payments](https://docs.hipay.com/guides/online-payments/recurring-payments/recurring-one-click-network-tokens) for the `eci` and `recurring_payment` values.
- **Token notifications:** your `tokenNotificationURL` endpoint receives Apple's notices about the merchant token. Check them before charging the next instalment: the app cannot tell whether the card got a merchant token.
- **Customer IP address:** we recommend storing it at enrolment and sending it as `ipaddr` on each order your backend places, for fraud screening. An IP address is personal data under the GDPR: declare and retain it accordingly.

!!! warning "Plans with nothing due today"
    Trial, deferred and bounded plans starting later still need an authorization at enrolment for the next instalments to be accepted. Until zero-amount authorization is available, your backend places an authorization for the smallest amount of the currency right after the enrolment, then cancels it. See [Capture and cancel](authorization-and-capture.md#capture-and-cancel).

## Limits

- One Apple Pay sheet at a time: a second call while one is open fails with a validation error.
- Do not cancel the call while the sheet is open: wait for the result, or the mandate is lost.
- A token that could not be obtained throws an error: no mandate, no order.
- An order the gateway refuses outright throws `API` or `CLIENT` (`.api`, `.client` in Swift).
- The SDK sets `recurring_payment` itself: the order options refuse it as a custom field.
- Enrol and pay refuses currencies with 3 decimals.
