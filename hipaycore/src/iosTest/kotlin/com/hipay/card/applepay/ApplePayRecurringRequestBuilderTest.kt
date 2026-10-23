@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.hipay.card.applepay

import com.hipay.card.validation.CardNetwork
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierBuddhist
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSCalendarIdentifierJapanese
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitEra
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSClassFromString
import platform.Foundation.NSDate
import platform.Foundation.NSDecimalNumber
import platform.Foundation.NSOrderedSame
import platform.Foundation.NSTimeZone
import platform.Foundation.NSURL
import platform.Foundation.systemTimeZone
import platform.Foundation.timeIntervalSinceDate
import platform.Foundation.timeZoneWithName
import platform.Foundation.valueForKey
import platform.darwin.NSObject
import platform.PassKit.PKPaymentRequest
import platform.PassKit.PKPaymentSummaryItem
import platform.PassKit.PKRecurringPaymentSummaryItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The recurring `PKPaymentRequest` built from checked terms. Pure PassKit data, so the summary lines,
 * the recurring request and its dates can all be pinned without a device.
 */
class ApplePayRecurringRequestBuilderTest {

    private val today = HiPayDate(2026, 10, 22)
    private val nextMonth = HiPayDate(2026, 11, 1)

    private fun sheet(currency: String = "EUR", amount: String = "20.00") = applePaySheetRequest(
        config = HiPayApplePayConfig(
            merchantIdentifier = "merchant.x",
            privateKeyPassword = "p12pass",
            merchantDisplayName = "MyShop",
        ),
        resolvedNetworks = listOf(CardNetwork.VISA),
        amount = amount,
        currencyCode = currency,
        countryCode = "FR",
    )

    private fun regular(
        amount: String = "20.00",
        interval: ApplePayRecurringInterval = ApplePayRecurringInterval.MONTH,
        intervalCount: Int = 1,
        startDate: HiPayDate? = null,
        endDate: HiPayDate? = null,
    ) = ApplePayRegularBilling("Monthly plan", amount, interval, intervalCount, startDate, endDate)

    private fun request(
        regularBilling: ApplePayRegularBilling = regular(),
        trialBilling: ApplePayTrialBilling? = null,
        oneOffLines: List<ApplePayOneOffLine> = emptyList(),
        billingAgreement: String? = null,
        currency: String = "EUR",
    ): PKPaymentRequest {
        val terms = ApplePayRecurringTerms(
            paymentDescription = "Premium subscription",
            regularBilling = regularBilling,
            trialBilling = trialBilling,
            oneOffLines = oneOffLines,
            total = null,
            managementURL = "https://shop.example/account",
            tokenNotificationURL = "https://shop.example/notify",
            billingAgreement = billingAgreement,
        )
        val resolved = resolveRecurringTerms(terms, currency, today)
        // The order carries the same total, at the currency's own scale (orders only check 2 decimals
        // in applePaySheetRequest, so the sheet is built directly here).
        val sheet = ApplePaySheetRequest("merchant.x", "MyShop", listOf(CardNetwork.VISA), resolved.total.decimal(), currency, "FR")
        return buildPaymentRequest(sheet, recurring = resolved, recurringSupported = true)
    }

    private fun ResolvedAmount.decimal(): String {
        val digits = minorUnits.toString().padStart(exponent + 1, '0')
        return if (exponent == 0) digits else digits.dropLast(exponent) + "." + digits.takeLast(exponent)
    }

    private fun simpleTerms(currency: String = "EUR", amount: String = "20.00") = resolveRecurringTerms(
        ApplePayRecurringTerms(
            "Premium subscription", regular(amount = amount), null, emptyList(), null,
            "https://shop.example/account", "https://shop.example/notify", null,
        ),
        currency,
        today,
    )

    private val PKPaymentRequest.items: List<PKPaymentSummaryItem>
        get() = paymentSummaryItems.map { it as PKPaymentSummaryItem }

    private fun assertLines(request: PKPaymentRequest, vararg expected: Pair<String, String>) {
        val items = request.items
        assertEquals(expected.map { it.first }, items.map { it.label })
        expected.zip(items).forEach { (line, item) -> assertAmount(line.second, item.amount) }
    }

    private fun assertAmount(expected: String, actual: NSDecimalNumber) {
        assertEquals(NSOrderedSame, actual.compare(NSDecimalNumber(string = expected)), "${actual.stringValue} != $expected")
    }

    /** Reads [date] back as Gregorian components in the device time zone. */
    private fun gregorianParts(date: NSDate?): List<Long> {
        val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian)!!
        calendar.timeZone = NSTimeZone.systemTimeZone
        val c = calendar.components(
            NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay or NSCalendarUnitHour or NSCalendarUnitMinute,
            fromDate = assertNotNull(date),
        )
        return listOf(c.year, c.month, c.day, c.hour, c.minute)
    }

    private fun noon(date: HiPayDate) = listOf(date.year.toLong(), date.month.toLong(), date.day.toLong(), 12L, 0L)

    private val PKPaymentRequest.regularItem: PKRecurringPaymentSummaryItem
        get() = assertNotNull(recurringPaymentRequest).regularBilling

    // --- Matrix: the plan shapes -----------------------------------------------------------------

    @Test
    fun simple_linesAreRegularThenTotal() {
        val request = request()
        assertLines(request, "Monthly plan" to "20.00", "MyShop" to "20.00")
        assertTrue(request.items[0] is PKRecurringPaymentSummaryItem)
        assertFalse(request.items[1] is PKRecurringPaymentSummaryItem)
        assertNull(request.regularItem.startDate)
        assertNull(request.regularItem.endDate)
    }

    @Test
    fun goodsPlusSubscription_linesAreOneOffRegularTotal() {
        val request = request(oneOffLines = listOf(ApplePayOneOffLine("Coffee machine", "200.00")))
        assertLines(request, "Coffee machine" to "200.00", "Monthly plan" to "20.00", "MyShop" to "220.00")
        assertFalse(request.items[0] is PKRecurringPaymentSummaryItem)
    }

    @Test
    fun prorata_totalIsTheOneOffLine() {
        val request = request(
            regularBilling = regular(amount = "29.90", startDate = nextMonth),
            oneOffLines = listOf(ApplePayOneOffLine("Prorata", "8.50")),
        )
        assertLines(request, "Prorata" to "8.50", "Monthly plan" to "29.90", "MyShop" to "8.50")
        assertEquals(noon(nextMonth), gregorianParts(request.regularItem.startDate))
    }

    @Test
    fun freeTrial_runsFromTodayToTheRegularStartWithTheRegularInterval() {
        val request = request(
            regularBilling = regular(interval = ApplePayRecurringInterval.WEEK, intervalCount = 2, startDate = nextMonth),
            trialBilling = ApplePayTrialBilling("Free month", "0.00"),
        )
        assertLines(request, "Free month" to "0.00", "Monthly plan" to "20.00", "MyShop" to "0.00")
        val trial = assertNotNull(assertNotNull(request.recurringPaymentRequest).trialBilling)
        val line = request.items[0] as PKRecurringPaymentSummaryItem
        listOf(trial, line).forEach {
            assertEquals("Free month", it.label)
            assertEquals(noon(today), gregorianParts(it.startDate))
            assertEquals(noon(nextMonth), gregorianParts(it.endDate))
            assertEquals(NSCalendarUnitDay, it.intervalUnit)
            assertEquals(14L, it.intervalCount)
        }
    }

    @Test
    fun paidTrial_totalIsTheTrialAmount() {
        val request = request(
            regularBilling = regular(startDate = nextMonth),
            trialBilling = ApplePayTrialBilling("Discovery month", "9.90"),
        )
        assertLines(request, "Discovery month" to "9.90", "Monthly plan" to "20.00", "MyShop" to "9.90")
    }

    @Test
    fun deferred_totalIsZero() {
        val request = request(regularBilling = regular(startDate = nextMonth, endDate = HiPayDate(2027, 10, 1)))
        assertLines(request, "Monthly plan" to "20.00", "MyShop" to "0.00")
        assertNull(assertNotNull(request.recurringPaymentRequest).trialBilling)
        assertEquals(noon(HiPayDate(2027, 10, 1)), gregorianParts(request.regularItem.endDate))
    }

    // --- Matrix: currencies, units, request fields -----------------------------------------------

    @Test
    fun currencies_amountsKeepTheirMinorUnit() {
        assertLines(request(regularBilling = regular(amount = "1200"), currency = "JPY"), "Monthly plan" to "1200", "MyShop" to "1200")
        assertLines(request(regularBilling = regular(amount = "12.345"), currency = "TND"), "Monthly plan" to "12.345", "MyShop" to "12.345")
        assertLines(request(regularBilling = regular(amount = "12.34")), "Monthly plan" to "12.34", "MyShop" to "12.34")
    }

    @Test
    fun everyTwoWeeks_isSentAsDayTimesFourteen() {
        val item = request(regularBilling = regular(interval = ApplePayRecurringInterval.WEEK, intervalCount = 2)).regularItem
        assertEquals(NSCalendarUnitDay, item.intervalUnit)
        assertEquals(14L, item.intervalCount)
    }

    @Test
    fun otherUnits_mapToTheirCalendarUnit() {
        mapOf(
            ApplePayRecurringInterval.DAY to NSCalendarUnitDay,
            ApplePayRecurringInterval.MONTH to NSCalendarUnitMonth,
            ApplePayRecurringInterval.YEAR to NSCalendarUnitYear,
        ).forEach { (interval, unit) ->
            val item = request(regularBilling = regular(interval = interval, intervalCount = 999)).regularItem
            assertEquals(unit, item.intervalUnit)
            assertEquals(999L, item.intervalCount)
        }
    }

    @Test
    fun recurringRequest_carriesDescriptionUrlsAndAgreement() {
        val recurring = assertNotNull(request(billingAgreement = "Cancel anytime.\nNo commitment.").recurringPaymentRequest)
        assertEquals("Premium subscription", recurring.paymentDescription)
        assertEquals("https://shop.example/account", recurring.managementURL.absoluteString)
        assertEquals("https://shop.example/notify", recurring.tokenNotificationURL?.absoluteString)
        assertEquals("Cancel anytime.\nNo commitment.", recurring.billingAgreement)
        assertNull(request().recurringPaymentRequest?.billingAgreement)
    }

    // The recurring request is created by name and filled by key-value coding: it must still be the
    // real PassKit class, and every property must read back, by name as well as typed.
    @Test
    fun recurringRequest_isThePassKitClassFilledByName() {
        val request = request(
            regularBilling = regular(startDate = nextMonth),
            trialBilling = ApplePayTrialBilling("Free month", "0.00"),
            billingAgreement = "Cancel anytime.",
        )
        val recurring = assertNotNull(request.valueForKey("recurringPaymentRequest") as? NSObject)
        assertTrue(recurring.isKindOfClass(NSClassFromString("PKRecurringPaymentRequest")))
        assertEquals("Premium subscription", recurring.valueForKey("paymentDescription"))
        assertEquals("https://shop.example/account", (recurring.valueForKey("managementURL") as NSURL).absoluteString)
        assertEquals("https://shop.example/notify", (recurring.valueForKey("tokenNotificationURL") as NSURL).absoluteString)
        assertEquals("Cancel anytime.", recurring.valueForKey("billingAgreement"))
        assertEquals("Monthly plan", (recurring.valueForKey("regularBilling") as PKRecurringPaymentSummaryItem).label)
        assertEquals("Free month", (recurring.valueForKey("trialBilling") as PKRecurringPaymentSummaryItem).label)
        val typed = assertNotNull(request.recurringPaymentRequest)
        assertEquals("Monthly plan", typed.regularBilling.label)
        assertEquals("Free month", typed.trialBilling?.label)
    }

    @Test
    fun recurringRequest_keepsTheMerchantAndCurrency() {
        val request = request()
        assertEquals("merchant.x", request.merchantIdentifier)
        assertEquals("EUR", request.currencyCode)
        assertEquals("FR", request.countryCode)
    }

    // --- Dates: noon, Gregorian, device time zone ------------------------------------------------

    // Read back, the noon date is 12:00 on that day in the Gregorian calendar, and the matching day in the
    // Buddhist and Japanese calendars.
    @Test
    fun noonDate_readsBackAsThatDayInEachCalendar() {
        val date = HiPayDate(2028, 2, 29).toNoonDate()
        assertEquals(listOf(2028L, 2L, 29L, 12L, 0L), gregorianParts(date))

        val buddhist = NSCalendar(calendarIdentifier = NSCalendarIdentifierBuddhist)!!
        buddhist.timeZone = NSTimeZone.systemTimeZone
        val b = buddhist.components(NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay, fromDate = date)
        assertEquals(listOf(2571L, 2L, 29L), listOf(b.year, b.month, b.day))

        val japanese = NSCalendar(calendarIdentifier = NSCalendarIdentifierJapanese)!!
        japanese.timeZone = NSTimeZone.systemTimeZone
        val j = japanese.components(NSCalendarUnitEra or NSCalendarUnitYear or NSCalendarUnitDay, fromDate = date)
        assertEquals(listOf(10L, 29L), listOf(j.year, j.day)) // Reiwa 10
    }

    @Test
    fun dates_followTheGivenTimeZone() {
        val tokyo = NSTimeZone.timeZoneWithName("Asia/Tokyo")!!
        val honolulu = NSTimeZone.timeZoneWithName("Pacific/Honolulu")!!
        val day = HiPayDate(2027, 3, 28)
        // Noon in Tokyo and noon in Honolulu are 19 hours apart: each is that zone's own noon.
        val gap = day.toNoonDate(honolulu).timeIntervalSinceDate(day.toNoonDate(tokyo))
        assertEquals(19.0 * 3600, gap)
    }

    @Test
    fun today_isTheGregorianDateOfNowInTheSystemTimeZone() {
        val today = todayLocalGregorian()
        val parts = gregorianParts(NSDate()).take(3)
        assertEquals(parts, listOf(today.year.toLong(), today.month.toLong(), today.day.toLong()))
    }

    // --- Matrix: iOS < 16 and no terms -----------------------------------------------------------

    // Terms on a system without recurring support: the guard refuses them with its VALIDATION message.
    @Test
    fun recurringUnsupported_failsWithTheRequiresIos16Message() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(), recurring = simpleTerms(), recurringSupported = false)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: requires iOS 16", e.message)
    }

    // Without the predicate the builder asks the OS: every simulator runtime here is iOS 16 or later.
    @Test
    fun defaultSupportCheck_onIos16OrLater_carriesTheRecurringRequest() {
        val request = buildPaymentRequest(sheet(), simpleTerms())
        assertNotNull(request.recurringPaymentRequest)
        assertEquals("Premium subscription", request.recurringPaymentRequest?.paymentDescription)
    }

    // The sheet shows the terms' total; the order charges its own amount. They must agree.
    @Test
    fun orderAmountDifferentFromTheTotal_isRejected() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(amount = "19.99"), recurring = simpleTerms(), recurringSupported = true)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: total must equal the order amount", e.message)
    }

    @Test
    fun orderCurrencyDifferentFromTheTerms_isRejected() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(currency = "EUR"), recurring = simpleTerms(currency = "usd"), recurringSupported = true)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: currency must match the payment currency", e.message)
    }

    // An order keeps its 2-decimal format: "1200.00" is the same amount as a JPY total of 1200.
    @Test
    fun orderAmountInTwoDecimals_matchesAZeroDecimalTotal() {
        val request = buildPaymentRequest(
            sheet(currency = "JPY", amount = "1200.00"),
            recurring = simpleTerms(currency = "JPY", amount = "1200"),
            recurringSupported = true,
        )
        assertLines(request, "Monthly plan" to "1200", "MyShop" to "1200")
    }

    // Every URL the shared grammar accepts also parses as NSURL, so the iOS check is only a safety net.
    @Test
    fun acceptedUrls_allParseAsNSURL() {
        listOf(
            "HTTPS://Shop.fr",
            "https://a:8443/p?q=1#f",
            "https://shop.example:8443/account?id=1&lang=fr#top",
            "https://xn--boutique--9ra.fr/account",
            "https://shop.example/a%20b",
            "https://shop.example/~user/(x)!$&'*+,;=:@",
        ).forEach { url ->
            val terms = ApplePayRecurringTerms(
                "Premium subscription", regular(), null, emptyList(), null, url, url, null,
            )
            val recurring = assertNotNull(
                buildPaymentRequest(sheet(), resolveRecurringTerms(terms, "EUR", today), true).recurringPaymentRequest,
            )
            assertEquals(url, recurring.managementURL.absoluteString)
        }
    }

    // No terms: the nominal request, property by property, whatever the OS.
    @Test
    fun noTerms_theNominalRequestIsUnchanged() {
        listOf(true, false).forEach { supported ->
            val request = buildPaymentRequest(sheet(), recurring = null, recurringSupported = supported)
            assertNull(request.recurringPaymentRequest)
            assertEquals(1, request.items.size)
            val total = request.items.single()
            assertFalse(total is PKRecurringPaymentSummaryItem)
            assertEquals("MyShop", total.label)
            assertAmount("20.00", total.amount)
            assertEquals("merchant.x", request.merchantIdentifier)
            assertEquals("EUR", request.currencyCode)
            assertEquals("FR", request.countryCode)
        }
        assertNull(buildPaymentRequest(sheet()).recurringPaymentRequest)
    }
}
