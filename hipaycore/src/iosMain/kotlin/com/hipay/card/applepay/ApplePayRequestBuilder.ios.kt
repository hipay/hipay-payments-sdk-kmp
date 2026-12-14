// PCI: com.hipay.card path — never log here.
@file:OptIn(ExperimentalForeignApi::class)

package com.hipay.card.applepay

import com.hipay.card.recurring.HiPayDate
import com.hipay.card.recurring.RecurringUnit
import com.hipay.card.recurring.ResolvedAmount
import com.hipay.card.recurring.ResolvedBilling
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.orderAmountMatches
import com.hipay.card.recurring.resolveRecurringTerms
import com.hipay.card.recurring.toNoonDate
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import platform.Foundation.NSCalendarUnit
import platform.Foundation.NSClassFromString
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSDecimalNumber
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSURL
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.darwin.NSObjectMeta
import platform.PassKit.PKMerchantCapability3DS
import platform.PassKit.PKPaymentRequest
import platform.PassKit.PKPaymentSummaryItem
import platform.PassKit.PKRecurringPaymentSummaryItem

/**
 * Builds the native `PKPaymentRequest` from the shared [ApplePaySheetRequest] (one place, both
 * channels): merchant id, 3DS capability, the selectable routable networks mapped via
 * [toPkPaymentNetwork], and a single summary item whose label = the merchant store name and amount =
 * the total. No billing/shipping contact fields are set, so the customer is asked for none.
 *
 * The amount format and the ISO codes are already validated by [applePaySheetRequest], so
 * `NSDecimalNumber` here can never end up as `notANumber` (which PassKit rejects with an
 * Objective-C exception Kotlin cannot catch).
 *
 * With [recurring] terms (already checked by [resolveRecurringTerms]) the request also carries a
 * `PKRecurringPaymentRequest`, and the summary lines are replaced by: the trial if any (its own
 * duration as interval), the regular instalment, then the total under the merchant store name. The recurring request
 * exists from iOS 16 only, so [recurringSupported] is checked before it is looked up. The terms'
 * total and currency must match the order's, or the sheet would show one amount and charge another.
 */
internal fun buildPaymentRequest(
    sheet: ApplePaySheetRequest,
    recurring: ResolvedRecurringTerms? = null,
    recurringSupported: Boolean = isRecurringSupported(),
): PKPaymentRequest {
    if (recurring != null) {
        if (!recurringSupported) throw recurringUnsupported()
        if (recurring.currency != sheet.currencyCode) {
            throw recurringFailure("currency must match the payment currency")
        }
        if (!orderAmountMatches(sheet.amount, recurring.total)) {
            throw recurringFailure("total must equal the order amount")
        }
    }
    // Networks Apple Pay does not carry (e.g. Bancontact) drop out here. If nothing survives, the
    // sheet would be presentable with no selectable card and fail opaquely — name the cause instead.
    val networks = sheet.supportedNetworks.mapNotNull { it.toPkPaymentNetwork() }
    if (networks.isEmpty()) {
        throw HiPayException(
            code = HiPayErrorCode.VALIDATION,
            message = "Apple Pay: none of the selectable networks is supported by Apple Pay",
        )
    }
    val request = PKPaymentRequest()
    request.merchantIdentifier = sheet.merchantIdentifier
    request.merchantCapabilities = PKMerchantCapability3DS
    request.countryCode = sheet.countryCode
    request.currencyCode = sheet.currencyCode
    request.supportedNetworks = networks
    if (recurring == null) {
        request.paymentSummaryItems = listOf(
            PKPaymentSummaryItem.summaryItemWithLabel(
                sheet.merchantDisplayName,
                NSDecimalNumber(string = sheet.amount),
            ),
        )
    } else {
        applyRecurringTerms(request, recurring, sheet.merchantDisplayName)
    }
    return request
}

internal fun isRecurringSupported(): Boolean = NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(
    cValue<NSOperatingSystemVersion> {
        majorVersion = 16
        minorVersion = 0
        patchVersion = 0
    },
)

private fun applyRecurringTerms(request: PKPaymentRequest, terms: ResolvedRecurringTerms, totalLabel: String) {
    val regular = terms.regular.toSummaryItem("regularBilling")
    val trial = terms.trial?.toSummaryItem("trialBilling")

    val managementURL = requireUrl(terms.managementURL, "managementURL")
    val tokenNotificationURL = requireUrl(terms.tokenNotificationURL, "tokenNotificationURL")
    val recurring = newRecurringPaymentRequest() ?: throw recurringUnsupported()
    recurring.setValue(terms.paymentDescription, forKey = "paymentDescription")
    recurring.setValue(regular, forKey = "regularBilling")
    recurring.setValue(managementURL, forKey = "managementURL")
    recurring.setValue(tokenNotificationURL, forKey = "tokenNotificationURL")
    recurring.setValue(terms.billingAgreement, forKey = "billingAgreement")
    recurring.setValue(trial, forKey = "trialBilling")
    request.setValue(recurring, forKey = "recurringPaymentRequest")

    val total = PKPaymentSummaryItem.summaryItemWithLabel(totalLabel, terms.total.toDecimalNumber())
    request.paymentSummaryItems = listOfNotNull(trial) + regular + total
}

private fun ResolvedBilling.toSummaryItem(parameter: String): PKRecurringPaymentSummaryItem {
    val item = PKRecurringPaymentSummaryItem()
    item.label = label
    item.amount = amount.toDecimalNumber()
    item.intervalUnit = unit.toCalendarUnit()
    item.intervalCount = count.toLong()
    item.startDate = startDate?.toDisplayableDate("$parameter.startDate")
    item.endDate = endDate?.toDisplayableDate("$parameter.endDate")
    return item
}

// Technical guard only: a year beyond what `NSDate` represents has no instant to show.
private fun HiPayDate.toDisplayableDate(parameter: String): NSDate =
    toNoonDate() ?: throw recurringFailure("$parameter is beyond the dates the device can show")

// Looked up by name so no binary references the iOS 16 class (see check-ios15-safe-linking.sh);
// `+new` because the designated initializer needs the class itself. Null when the class is absent.
@OptIn(BetaInteropApi::class)
private fun newRecurringPaymentRequest(): NSObject? =
    (NSClassFromString("PKRecurringPaymentRequest") as? NSObjectMeta)?.new() as? NSObject

private fun recurringUnsupported() = recurringFailure("requires iOS 16")

private fun recurringFailure(reason: String) = HiPayException(
    code = HiPayErrorCode.VALIDATION,
    message = "Apple Pay recurring: $reason",
)

// Built from integer minor units, so the device locale can never change the amount.
private fun ResolvedAmount.toDecimalNumber(): NSDecimalNumber =
    NSDecimalNumber(mantissa = minorUnits.toULong(), exponent = (-exponent).toShort(), isNegative = false)

private fun RecurringUnit.toCalendarUnit(): NSCalendarUnit = when (this) {
    RecurringUnit.DAY -> NSCalendarUnitDay
    RecurringUnit.MONTH -> NSCalendarUnitMonth
    RecurringUnit.YEAR -> NSCalendarUnitYear
}

// The shared check is only https and a host; NSURL refuses the rest of a malformed URL (a space, say).
private fun requireUrl(value: String, parameter: String): NSURL = NSURL.URLWithString(value)
    ?: throw HiPayException(
        code = HiPayErrorCode.VALIDATION,
        message = "Apple Pay recurring: $parameter must be a valid https URL",
    )
