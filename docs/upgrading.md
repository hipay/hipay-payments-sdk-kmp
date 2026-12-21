# Upgrading

This page lists what changes for your integration when you move to a new SDK version.

## To 1.3.0

### Android

**BREAKING (JPY, KRW, TND… only): the order amount must have exactly the decimals of its currency (ISO
4217).** `"10.00"` in EUR is unchanged and `"10"` in EUR is still refused; `"1200"` in JPY is now accepted and `"1200.00"` refused, `"12.345"` in TND accepted. The SDK
sends the amount as typed, never rewritten; your backend signs it formatted like `number_format(amount, 2)`:
see [Order signature](reference/order-signature.md).

**`recurring_payment` is refused as a custom order field**: the SDK sets it itself. Building the options
with it now fails with a `VALIDATION` error.

**A closed interrupted-payment entry no longer reopens on refresh**, sales included.

**New: authorization and capture.** See [Authorization and capture](reference/authorization-and-capture.md).

### iOS

**BREAKING (JPY, KRW, TND… only): the order amount must have exactly the decimals of its currency (ISO
4217).** `"10.00"` in EUR is unchanged and `"10"` in EUR is still refused; `"1200"` in JPY is now accepted and `"1200.00"` refused, `"12.345"` in TND accepted. The SDK
sends the amount as typed, never rewritten; your backend signs it formatted like `number_format(amount, 2)`:
see [Order signature](reference/order-signature.md).

**`recurring_payment` is refused as a custom order field**: the SDK sets it itself. Building the options
with it now fails with a `VALIDATION` error.

**A closed interrupted-payment entry no longer reopens on refresh**, sales included.

**New: authorization and capture.** See [Authorization and capture](reference/authorization-and-capture.md).

**New: Apple Pay subscriptions (iOS 16).** See [Apple Pay subscriptions](reference/apple-pay-subscriptions.md).

### Compose Multiplatform

**BREAKING (JPY, KRW, TND… only): the order amount must have exactly the decimals of its currency (ISO
4217).** `"10.00"` in EUR is unchanged and `"10"` in EUR is still refused; `"1200"` in JPY is now accepted and `"1200.00"` refused, `"12.345"` in TND accepted. The SDK
sends the amount as typed, never rewritten; your backend signs it formatted like `number_format(amount, 2)`:
see [Order signature](reference/order-signature.md).

**`recurring_payment` is refused as a custom order field**: the SDK sets it itself. Building the options
with it now fails with a `VALIDATION` error.

**A closed interrupted-payment entry no longer reopens on refresh**, sales included.

**`createPendingPaymentStore` is deprecated on iOS**: use `rememberHiPayPaymentRecovery`. It keeps working
and reads the same entries.

**New: authorization and capture.** See [Authorization and capture](reference/authorization-and-capture.md).

**New: Apple Pay subscriptions (iOS 16).** See [Apple Pay subscriptions](reference/apple-pay-subscriptions.md).

## To 1.2.0

### Android

**BREAKING: the card component no longer adds its own outer margin**, matching iOS. Add your own padding around
it if you relied on the margin it used to add; otherwise your layout is tighter by that amount.

**A lost connection no longer reports a failure.** The outcome comes back as pending: the SDK cannot
know whether the gateway took the payment, and reporting a failure would be the one way it could make
you refuse an order that was charged. If your code treats "not completed" as "not paid", change it to
read the outcome: a pending payment is reconciled, not refused.

**The entered card is cleared when a payment ends, whatever the outcome.** A payer retrying after a
refusal now re-enters the card; previously the fields stayed filled.

**Deleting the selected saved card now selects the most recent card left**, instead of dropping to the
card-entry fields while other cards are still saved.

**New: an interrupted payment can be found again.** See [Interrupted payments](reference/android-integration.md#interrupted-payments).
Nothing to do to keep the old behaviour, but a payment left unresolved by a crash or a kill is now
recoverable on your own order id.

**New: the SDK reports each payment journey to HiPay**, carrying your order id, HiPay's transaction
reference, the amount and your application's identifier. There is nothing to configure, but you
must declare it when you publish. See [Privacy and store declarations](reference/privacy.md).

### iOS

**BREAKING, Swift only: `HiPayCardEntryStyle` gained `fieldSpacing`.** Swift code building the style with its memberwise initializer must pass it; building it by mutation needs no change. See [Styling](reference/ios-configuration.md#styling).

**The framework is now dynamic and ships its debug symbols.** See [Crash reports and symbols](reference/ios-configuration.md#crash-reports-and-symbols). Xcode embeds and signs it as before; nothing to change.

**A lost connection no longer reports a failure.** The outcome comes back as pending: the SDK cannot
know whether the gateway took the payment, and reporting a failure would be the one way it could make
you refuse an order that was charged. If your code treats "not completed" as "not paid", change it to
read the outcome: a pending payment is reconciled, not refused.

**The entered card is cleared when a payment ends, whatever the outcome.** A payer retrying after a
refusal now re-enters the card; previously the fields stayed filled.

**Deleting the selected saved card now selects the most recent card left**, instead of dropping to the
card-entry fields while other cards are still saved.

**New: an interrupted payment can be found again.** See [Interrupted payments](reference/ios-integration.md#interrupted-payments).
Nothing to do to keep the old behaviour, but a payment left unresolved by a crash or a kill is now
recoverable on your own order id.

**New: the SDK reports each payment journey to HiPay**, carrying your order id, HiPay's transaction
reference, the amount and your application's identifier. There is nothing to configure, but you
must declare it when you publish. See [Privacy and store declarations](reference/privacy.md).

The card fields now look locked while a payment is running, greyed out as they already were on
the other platforms.

### Compose Multiplatform

**BREAKING: the card component no longer adds its own outer margin**, matching iOS. Add your own padding around
it if you relied on the margin it used to add; otherwise your layout is tighter by that amount.

**A lost connection no longer reports a failure.** The outcome comes back as pending: the SDK cannot
know whether the gateway took the payment, and reporting a failure would be the one way it could make
you refuse an order that was charged. If your code treats "not completed" as "not paid", change it to
read the outcome: a pending payment is reconciled, not refused.

**The entered card is cleared when a payment ends, whatever the outcome.** A payer retrying after a
refusal now re-enters the card; previously the fields stayed filled.

**Deleting the selected saved card now selects the most recent card left**, instead of dropping to the
card-entry fields while other cards are still saved.

**New: an interrupted payment can be found again.** See [Interrupted payments](reference/cmp-integration.md#interrupted-payments).
Nothing to do to keep the old behaviour, but a payment left unresolved by a crash or a kill is now
recoverable on your own order id.

**New: the SDK reports each payment journey to HiPay**, carrying your order id, HiPay's transaction
reference, the amount and your application's identifier. There is nothing to configure, but you
must declare it when you publish. See [Privacy and store declarations](reference/privacy.md).

## From 1.0.0

### Android

**Required: the return deep link changed host.** It is now
`{yourScheme}://hipay-payments/gateway/orders/{orderId}/{status}`; `hipay-fullservice` is no longer used.
Update the `intent-filter` that catches the return:

```xml
<data android:scheme="yourscheme" android:host="hipay-payments" />
```

If you keep the old host, the browser returns to a URL nothing handles: the payment never resumes,
with no error raised and nothing logged. Nothing changes on the gateway side: the SDK sends
these URLs per order.

One source break, and it can only reach your **UI tests**: `HiPayCardEntryTags.SAVED_CARDS_HEADER`
is removed. The collapsible "Saved cards" header it identified no longer exists: the list now shows
the most recent cards with a "Show more" control (`HiPayCardEntryTags.SHOW_MORE`), and the
expand/collapse state moved onto the "New card" row. Application code is unaffected.

Behaviour to expect: opening the new-card form no longer collapses the saved-card list.

### iOS

**One required change: the return deep link changed host.** It is now
`{yourScheme}://hipay-payments/gateway/orders/{orderId}/{status}`; `hipay-fullservice` is no longer used. The
SDK builds and parses it for you on the turnkey path, so a card integration needs no edit. If you
build the five redirect URLs yourself against the headless core, read the host from
`CallbackHostKt.HIPAY_CALLBACK_HOST` or build the prefix with
`CallbackHostKt.hipayCallbackBase(scheme:orderId:)` rather than retyping it.

No source break and no behaviour change on iOS. One-click is no longer flagged experimental, and
Apple Pay is new. See [Apple Pay](reference/apple-pay.md).

### Compose Multiplatform

**Required: the return deep link changed host.** It is now
`{yourScheme}://hipay-payments/gateway/orders/{orderId}/{status}`; `hipay-fullservice` is no longer used. On
the Android side of your CMP app, update the `intent-filter`
(`<data android:scheme="yourscheme" android:host="hipay-payments" />`); if you build the redirect URLs
yourself against the headless core, read the host from `HIPAY_CALLBACK_HOST` or build the prefix with
`hipayCallbackBase(scheme, orderId)`. If you keep the old host, the payment never resumes after 3DS, with no error
and nothing logged.

No source break. One behaviour change: opening the new-card form no longer collapses the saved-card
list, and the "Saved cards" header is no longer a toggle; a "Show more" control reveals the cards
beyond the display count.

The controller also accepts `currency` and `savedCardsDisplayCount`, both optional with defaults, so
existing call sites compile unchanged.
