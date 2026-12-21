@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.hipay.card.applepay

import com.hipay.card.recurring.HiPayDate
import com.hipay.card.recurring.RecurringBilling
import com.hipay.card.recurring.RecurringInterval
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.RecurringTerms
import com.hipay.card.recurring.ResolvedAmount
import com.hipay.card.recurring.ResolvedBilling
import com.hipay.card.recurring.ResolvedRecurringTerms
import com.hipay.card.recurring.TrialBilling
import com.hipay.card.recurring.resolveRecurringTerms
import com.hipay.card.recurring.toNoonDate
import com.hipay.card.recurring.todayLocalGregorian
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
import platform.PassKit.PKMerchantCapability3DS
import platform.PassKit.PKPaymentNetworkCartesBancaires
import platform.PassKit.PKPaymentNetworkVisa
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
 * The recurring `PKPaymentRequest` built from checked terms, per plan type. Pure PassKit data, so the
 * summary lines, their dates, units and amounts, and the recurring request can be pinned without a
 * device. `today` is fixed at the acceptance criteria's date; the terms default to its background.
 */
class ApplePayRecurringRequestBuilderTest {

    private val today = "2026-10-20"
    private val todayDay = HiPayDate(2026, 10, 20)

    private fun sheet(currency: String = "EUR", amount: String = "9.99") = applePaySheetRequest(
        config = HiPayApplePayConfig(
            merchantIdentifier = "merchant.x",
            privateKeyPassword = "p12pass",
            merchantDisplayName = "Abonnement Demo HiPay",
        ),
        resolvedNetworks = listOf(CardNetwork.VISA),
        amount = amount,
        currencyCode = currency,
        countryCode = "FR",
    )

    private fun regular(
        amount: String = "9.99",
        interval: RecurringInterval = RecurringInterval.MONTH,
        intervalCount: Int = 1,
        startDate: String? = null,
        endDate: String? = null,
    ) = RecurringBilling("Abonnement Demo HiPay", amount, interval, intervalCount, startDate, endDate)

    private fun terms(
        plan: RecurringPlan = RecurringPlan.SIMPLE,
        regularBilling: RecurringBilling = regular(),
        trialBilling: TrialBilling? = null,
        managementURL: String = "https://demo.hipay.com/abonnement",
        billingAgreement: String? = "You will be charged 9.99 EUR every month. Cancel anytime.",
    ) = RecurringTerms(
        plan, "Abonnement Demo HiPay", regularBilling, trialBilling, managementURL,
        "https://demo.hipay.com/notify", billingAgreement,
    )

    /** Builds the request with the order carrying the resolved total, at the currency's own scale. */
    private fun request(terms: RecurringTerms = terms(), currency: String = "EUR"): PKPaymentRequest {
        val resolved = resolveRecurringTerms(terms, currency, today)
        // Built directly, without the sheet checks: only the request built from it is under test here.
        val sheet = ApplePaySheetRequest(
            "merchant.x", "Abonnement Demo HiPay", listOf(CardNetwork.VISA), resolved.total.decimal(), currency, "FR",
        )
        return buildPaymentRequest(sheet, recurring = resolved, recurringSupported = true)
    }

    private fun ResolvedAmount.decimal(): String {
        val digits = minorUnits.toString().padStart(exponent + 1, '0')
        return if (exponent == 0) digits else digits.dropLast(exponent) + "." + digits.takeLast(exponent)
    }

    private val PKPaymentRequest.items: List<PKPaymentSummaryItem>
        get() = paymentSummaryItems.map { it as PKPaymentSummaryItem }

    private val PKPaymentRequest.recurringItems: List<PKRecurringPaymentSummaryItem>
        get() = items.dropLast(1).map { it as PKRecurringPaymentSummaryItem }

    private fun assertLines(request: PKPaymentRequest, vararg expected: Pair<String, String>) {
        val items = request.items
        assertEquals(expected.map { it.first }, items.map { it.label })
        expected.zip(items).forEach { (line, item) -> assertAmount(line.second, item.amount) }
        assertFalse(items.last() is PKRecurringPaymentSummaryItem, "the total is a plain line")
    }

    private fun assertAmount(expected: String, actual: NSDecimalNumber) {
        assertEquals(NSOrderedSame, actual.compare(NSDecimalNumber(string = expected)), "${actual.stringValue} != $expected")
    }

    /** Asserts a recurring line's interval and its start/end days (null = absent, so "from now"). */
    private fun assertSchedule(
        item: PKRecurringPaymentSummaryItem,
        unit: ULong,
        count: Long,
        start: HiPayDate?,
        end: HiPayDate?,
    ) {
        assertEquals(unit, item.intervalUnit)
        assertEquals(count, item.intervalCount)
        if (start == null) assertNull(item.startDate) else assertEquals(noon(start), gregorianParts(item.startDate))
        if (end == null) assertNull(item.endDate) else assertEquals(noon(end), gregorianParts(item.endDate))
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

    // --- Sheet of a plan without trial (one test per Examples row) -------------------------------

    @Test
    fun sheet_simple_oneLineFromNowMonthly_totalIsTheAmount() {
        val request = request()
        assertLines(request, "Abonnement Demo HiPay" to "9.99", "Abonnement Demo HiPay" to "9.99")
        assertSchedule(request.recurringItems.single(), NSCalendarUnitMonth, 1, start = null, end = null)
        assertNull(assertNotNull(request.recurringPaymentRequest).trialBilling)
    }

    @Test
    fun sheet_deferred_oneLineStartingOnTheStartDate_totalIsZero() {
        val request = request(terms(RecurringPlan.DEFERRED, regular(startDate = "2026-11-15")))
        assertLines(request, "Abonnement Demo HiPay" to "9.99", "Abonnement Demo HiPay" to "0")
        assertSchedule(request.recurringItems.single(), NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 15), end = null)
    }

    @Test
    fun sheet_boundedImmediate_oneLineFromNowUntilTheEnd_totalIsTheAmount() {
        val request = request(terms(RecurringPlan.BOUNDED, regular(endDate = "2027-09-20")))
        assertLines(request, "Abonnement Demo HiPay" to "9.99", "Abonnement Demo HiPay" to "9.99")
        assertSchedule(request.recurringItems.single(), NSCalendarUnitMonth, 1, start = null, end = HiPayDate(2027, 9, 20))
    }

    @Test
    fun sheet_boundedFuture_oneLineFromStartToEnd_totalIsZero() {
        val request = request(
            terms(RecurringPlan.BOUNDED, regular(startDate = "2026-11-15", endDate = "2027-10-15")),
        )
        assertLines(request, "Abonnement Demo HiPay" to "9.99", "Abonnement Demo HiPay" to "0")
        assertSchedule(request.recurringItems.single(), NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 15), HiPayDate(2027, 10, 15))
    }

    // The end of the subscription goes to PassKit as is: the sheet shows the span, here 12 months.
    @Test
    fun sheet_boundedTwelveMonths_endDateIsTheEndOfTheSubscription() {
        val request = request(
            terms(RecurringPlan.BOUNDED, regular(startDate = "2026-12-17", endDate = "2027-12-17")),
        )
        assertSchedule(request.recurringItems.single(), NSCalendarUnitMonth, 1, HiPayDate(2026, 12, 17), HiPayDate(2027, 12, 17))
    }

    // --- Sheet of a trial plan (one test per Examples row) ---------------------------------------

    private fun assertTrialSheet(amount: String) {
        val trialBilling = TrialBilling("Abonnement Demo HiPay (trial)", amount, RecurringInterval.MONTH, 1)
        val request = request(terms(RecurringPlan.TRIAL, trialBilling = trialBilling))
        assertLines(
            request,
            "Abonnement Demo HiPay (trial)" to amount,
            "Abonnement Demo HiPay" to "9.99",
            "Abonnement Demo HiPay" to amount,
        )
        val (trialLine, regularLine) = request.recurringItems
        // The trial line carries the trial's own duration; the regular line starts when it ends.
        assertSchedule(trialLine, NSCalendarUnitMonth, 1, todayDay, HiPayDate(2026, 11, 20))
        assertSchedule(regularLine, NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 20), end = null)
        val recurring = assertNotNull(request.recurringPaymentRequest)
        val trial = assertNotNull(recurring.trialBilling)
        assertSchedule(trial, NSCalendarUnitMonth, 1, todayDay, HiPayDate(2026, 11, 20))
        assertSchedule(recurring.regularBilling, NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 20), end = null)
    }

    @Test
    fun sheet_trialFree_trialLineThenRegularLine_totalIsZero() = assertTrialSheet("0")

    @Test
    fun sheet_trialPaid_trialLineThenRegularLine_totalIsTheTrialAmount() = assertTrialSheet("1.00")

    @Test
    fun sheet_trialInWeeks_trialLineInDays() {
        val trialBilling = TrialBilling("Trial", "0", RecurringInterval.WEEK, 2)
        val request = request(terms(RecurringPlan.TRIAL, trialBilling = trialBilling))
        assertSchedule(request.recurringItems.first(), NSCalendarUnitDay, 14, todayDay, HiPayDate(2026, 11, 3))
        assertSchedule(request.regularItem, NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 3), end = null)
    }

    // --- Interval in weeks -----------------------------------------------------------------------

    @Test
    fun interval_twoWeeks_isSentAsDayTimesFourteen() {
        val request = request(terms(regularBilling = regular(interval = RecurringInterval.WEEK, intervalCount = 2)))
        assertSchedule(request.regularItem, NSCalendarUnitDay, 14, start = null, end = null)
    }

    @Test
    fun interval_otherUnits_mapToTheirCalendarUnit() {
        mapOf(
            RecurringInterval.DAY to NSCalendarUnitDay,
            RecurringInterval.MONTH to NSCalendarUnitMonth,
            RecurringInterval.YEAR to NSCalendarUnitYear,
        ).forEach { (interval, unit) ->
            val item = request(terms(regularBilling = regular(interval = interval, intervalCount = 999))).regularItem
            assertEquals(unit, item.intervalUnit)
            assertEquals(999L, item.intervalCount)
        }
    }

    // --- Currencies and request fields -----------------------------------------------------------

    @Test
    fun currencies_amountsKeepTheirMinorUnit() {
        assertLines(request(terms(regularBilling = regular(amount = "1200")), "JPY"), "Abonnement Demo HiPay" to "1200", "Abonnement Demo HiPay" to "1200")
        assertLines(request(terms(regularBilling = regular(amount = "12.345")), "TND"), "Abonnement Demo HiPay" to "12.345", "Abonnement Demo HiPay" to "12.345")
    }

    @Test
    fun recurringRequest_carriesDescriptionUrlsAndAgreement() {
        val recurring = assertNotNull(request().recurringPaymentRequest)
        assertEquals("Abonnement Demo HiPay", recurring.paymentDescription)
        assertEquals("https://demo.hipay.com/abonnement", recurring.managementURL.absoluteString)
        assertEquals("https://demo.hipay.com/notify", recurring.tokenNotificationURL?.absoluteString)
        assertEquals("You will be charged 9.99 EUR every month. Cancel anytime.", recurring.billingAgreement)
        assertNull(request(terms(billingAgreement = null)).recurringPaymentRequest?.billingAgreement)
    }

    @Test
    fun recurringRequest_keepsTheMerchantAndCurrency() {
        val request = request()
        assertEquals("merchant.x", request.merchantIdentifier)
        assertEquals("EUR", request.currencyCode)
        assertEquals("FR", request.countryCode)
    }

    // Three distinct texts, each in its own place: the store name on the total, the plan label on the
    // recurring lines, the description on the recurring request.
    @Test
    fun labels_comeFromTheirOwnSources() {
        listOf(
            null,
            TrialBilling("Gold trial", "0", RecurringInterval.MONTH, 1),
        ).forEach { trialBilling ->
            val terms = RecurringTerms(
                if (trialBilling == null) RecurringPlan.SIMPLE else RecurringPlan.TRIAL,
                "Plan Gold",
                RecurringBilling("Gold monthly", "9.99", RecurringInterval.MONTH, 1, null, null),
                trialBilling,
                "https://demo.hipay.com/abonnement",
                "https://demo.hipay.com/notify",
                null,
            )
            val resolved = resolveRecurringTerms(terms, "EUR", today)
            val sheet = ApplePaySheetRequest("merchant.x", "Shop", listOf(CardNetwork.VISA), resolved.total.decimal(), "EUR", "FR")
            val request = buildPaymentRequest(sheet, recurring = resolved, recurringSupported = true)

            val expectedLabels = listOfNotNull(trialBilling?.label, "Gold monthly", "Shop")
            assertEquals(expectedLabels, request.items.map { it.label })
            val recurring = assertNotNull(request.recurringPaymentRequest)
            assertEquals("Gold monthly", recurring.regularBilling.label)
            assertEquals(trialBilling?.label, recurring.trialBilling?.label)
            assertEquals("Plan Gold", recurring.paymentDescription)
            assertEquals("Plan Gold", (request.valueForKey("recurringPaymentRequest") as NSObject).valueForKey("paymentDescription"))
        }
    }

    // A trial plan with a last payment: the trial runs to the start, the regular line from it to the end.
    @Test
    fun sheet_trialWithAnEndDate_regularLineRunsFromTheTrialEndToTheEndDate() {
        val trialBilling = TrialBilling("Abonnement Demo HiPay (trial)", "0", RecurringInterval.MONTH, 1)
        val request = request(terms(RecurringPlan.TRIAL, regular(endDate = "2027-11-20"), trialBilling))
        assertLines(
            request,
            "Abonnement Demo HiPay (trial)" to "0",
            "Abonnement Demo HiPay" to "9.99",
            "Abonnement Demo HiPay" to "0",
        )
        val (trialLine, regularLine) = request.recurringItems
        assertSchedule(trialLine, NSCalendarUnitMonth, 1, todayDay, HiPayDate(2026, 11, 20))
        assertSchedule(regularLine, NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 20), HiPayDate(2027, 11, 20))
        assertSchedule(request.regularItem, NSCalendarUnitMonth, 1, HiPayDate(2026, 11, 20), HiPayDate(2027, 11, 20))
    }

    // The recurring sheet keeps the nominal one's 3DS capability, network order and absence of contact fields.
    @Test
    fun recurringRequest_keeps3dsNetworksAndNoContactFields() {
        val resolved = resolveRecurringTerms(terms(), "EUR", today)
        val sheet = { networks: List<CardNetwork> ->
            ApplePaySheetRequest("merchant.x", "Abonnement Demo HiPay", networks, "9.99", "EUR", "FR")
        }
        val request = buildPaymentRequest(sheet(listOf(CardNetwork.VISA, CardNetwork.CB)), resolved, true)
        assertEquals(PKMerchantCapability3DS, request.merchantCapabilities)
        assertEquals(listOf(PKPaymentNetworkVisa, PKPaymentNetworkCartesBancaires), request.supportedNetworks)
        assertTrue(request.requiredBillingContactFields.orEmpty().isEmpty())
        assertTrue(request.requiredShippingContactFields.orEmpty().isEmpty())

        val e = assertFailsWith<HiPayException> { buildPaymentRequest(sheet(listOf(CardNetwork.BCMC)), resolved, true) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
    }

    // --- iOS 15 safety: the recurring request is created by name ---------------------------------

    // It must still be the real PassKit class, and every property must read back, by name as well as typed.
    @Test
    fun recurringRequest_isThePassKitClassFilledByName() {
        val trialBilling = TrialBilling("Abonnement Demo HiPay (trial)", "0", RecurringInterval.MONTH, 1)
        val request = request(terms(RecurringPlan.TRIAL, trialBilling = trialBilling))
        val recurring = assertNotNull(request.valueForKey("recurringPaymentRequest") as? NSObject)
        assertTrue(recurring.isKindOfClass(NSClassFromString("PKRecurringPaymentRequest")))
        assertEquals("Abonnement Demo HiPay", recurring.valueForKey("paymentDescription"))
        assertEquals("https://demo.hipay.com/abonnement", (recurring.valueForKey("managementURL") as NSURL).absoluteString)
        assertEquals("https://demo.hipay.com/notify", (recurring.valueForKey("tokenNotificationURL") as NSURL).absoluteString)
        assertEquals("You will be charged 9.99 EUR every month. Cancel anytime.", recurring.valueForKey("billingAgreement"))
        assertEquals("Abonnement Demo HiPay", (recurring.valueForKey("regularBilling") as PKRecurringPaymentSummaryItem).label)
        assertEquals("Abonnement Demo HiPay (trial)", (recurring.valueForKey("trialBilling") as PKRecurringPaymentSummaryItem).label)
        val typed = assertNotNull(request.recurringPaymentRequest)
        assertEquals("Abonnement Demo HiPay", typed.regularBilling.label)
        assertEquals("Abonnement Demo HiPay (trial)", typed.trialBilling?.label)
    }

    // Terms on a system without recurring support: the guard refuses them with its VALIDATION message.
    @Test
    fun recurringUnsupported_failsWithTheRequiresIos16Message() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(), recurring = resolveRecurringTerms(terms(), "EUR", today), recurringSupported = false)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: requires iOS 16", e.message)
    }

    // Without the predicate the builder asks the OS: every simulator runtime here is iOS 16 or later.
    @Test
    fun defaultSupportCheck_onIos16OrLater_carriesTheRecurringRequest() {
        val request = buildPaymentRequest(sheet(), resolveRecurringTerms(terms(), "EUR", today))
        assertEquals("Abonnement Demo HiPay", request.recurringPaymentRequest?.paymentDescription)
    }

    // --- Order amount and currency ---------------------------------------------------------------

    // The sheet shows the terms' total; the order charges its own amount. They must agree.
    @Test
    fun orderAmountDifferentFromTheTotal_isRejected() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(amount = "19.99"), resolveRecurringTerms(terms(), "EUR", today), true)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: total must equal the order amount", e.message)
        // A deferred plan is due 0 today: an order for the regular amount does not match.
        assertFailsWith<HiPayException> {
            val deferred = terms(RecurringPlan.DEFERRED, regular(startDate = "2026-11-15"))
            buildPaymentRequest(sheet(), resolveRecurringTerms(deferred, "EUR", today), true)
        }
    }

    @Test
    fun orderCurrencyDifferentFromTheTerms_isRejected() {
        val e = assertFailsWith<HiPayException> {
            buildPaymentRequest(sheet(currency = "EUR"), resolveRecurringTerms(terms(), "usd", today), true)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: currency must match the payment currency", e.message)
    }

    // A JPY order carries no decimals: "1200" is the same amount as a JPY total of 1200.
    @Test
    fun orderAmountInTheCurrencyDecimals_matchesAZeroDecimalTotal() {
        val request = buildPaymentRequest(
            sheet(currency = "JPY", amount = "1200"),
            resolveRecurringTerms(terms(regularBilling = regular(amount = "1200")), "JPY", today),
            true,
        )
        assertLines(request, "Abonnement Demo HiPay" to "1200", "Abonnement Demo HiPay" to "1200")
    }

    // These URLs pass the shared https-and-host check and parse as NSURL unchanged.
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
            val recurring = assertNotNull(request(terms(managementURL = url)).recurringPaymentRequest)
            assertEquals(url, recurring.managementURL.absoluteString)
        }
    }

    // The shared check is only https and a host: NSURL refuses the rest of a malformed URL, by name.
    @Test
    fun urlRefusedByNSURL_failsNamingTheField() {
        val e = assertFailsWith<HiPayException> { request(terms(managementURL = "https://a b/")) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: managementURL must be a valid https URL", e.message)
    }

    @Test
    fun tokenNotificationUrlRefusedByNSURL_failsNamingTheField() {
        val terms = RecurringTerms(
            RecurringPlan.SIMPLE, "Abonnement Demo HiPay", regular(), null,
            "https://demo.hipay.com/abonnement", "https://a b/", null,
        )
        val e = assertFailsWith<HiPayException> { request(terms) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: tokenNotificationURL must be a valid https URL", e.message)
    }

    // Technical guard: a year NSDate cannot represent fails by name, not with a crash. A date string
    // cannot carry such a year, so the checked terms are built directly.
    @Test
    fun dateBeyondNSDate_failsNamingTheField() {
        val deferred = terms(RecurringPlan.DEFERRED, regular(startDate = "2026-11-15"))
        val checked = resolveRecurringTerms(deferred, "EUR", today)
        val far = ResolvedRecurringTerms(
            checked.today, checked.plan, checked.currency, checked.paymentDescription, checked.trial,
            ResolvedBilling(
                checked.regular.label, checked.regular.amount, checked.regular.unit, checked.regular.count,
                HiPayDate(1_000_000, 1, 1), null,
            ),
            checked.total, checked.managementURL, checked.tokenNotificationURL, checked.billingAgreement,
        )
        val e = assertFailsWith<HiPayException> { buildPaymentRequest(sheet(amount = "0.00"), far, true) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: regularBilling.startDate is beyond the dates the device can show", e.message)
    }

    // --- Dates: noon, Gregorian, device time zone ------------------------------------------------

    // Read back, the noon date is 12:00 on that day in the Gregorian calendar, and the matching day in the
    // Buddhist and Japanese calendars.
    @Test
    fun noonDate_readsBackAsThatDayInEachCalendar() {
        val date = assertNotNull(HiPayDate(2028, 2, 29).toNoonDate())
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
        val gap = assertNotNull(day.toNoonDate(honolulu)).timeIntervalSinceDate(assertNotNull(day.toNoonDate(tokyo)))
        assertEquals(19.0 * 3600, gap)
    }

    @Test
    fun today_isTheGregorianDateOfNowInTheSystemTimeZone() {
        val today = todayLocalGregorian()
        val parts = gregorianParts(NSDate()).take(3)
        assertEquals(parts, listOf(today.year.toLong(), today.month.toLong(), today.day.toLong()))
    }

    // Today is read in the given time zone: at any instant, the zones fourteen hours ahead of and eleven
    // hours behind UTC cannot both share UTC's date, so a computation in UTC fails one of them.
    @Test
    fun today_followsTheGivenTimeZone() {
        listOf("Pacific/Kiritimati", "Pacific/Pago_Pago").forEach { name ->
            val zone = assertNotNull(NSTimeZone.timeZoneWithName(name))
            val today = todayLocalGregorian(zone)
            val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian)!!
            calendar.timeZone = zone
            val now = calendar.components(NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay, fromDate = NSDate())
            assertEquals(listOf(now.year, now.month, now.day), listOf(today.year.toLong(), today.month.toLong(), today.day.toLong()), name)
        }
    }

    // --- No terms --------------------------------------------------------------------------------

    // No terms: the nominal request, property by property, whatever the OS.
    @Test
    fun noTerms_theNominalRequestIsUnchanged() {
        listOf(true, false).forEach { supported ->
            val request = buildPaymentRequest(sheet(), recurring = null, recurringSupported = supported)
            assertNull(request.recurringPaymentRequest)
            assertEquals(1, request.items.size)
            val total = request.items.single()
            assertFalse(total is PKRecurringPaymentSummaryItem)
            assertEquals("Abonnement Demo HiPay", total.label)
            assertAmount("9.99", total.amount)
            assertEquals("merchant.x", request.merchantIdentifier)
            assertEquals("EUR", request.currencyCode)
            assertEquals("FR", request.countryCode)
        }
        assertNull(buildPaymentRequest(sheet()).recurringPaymentRequest)
    }
}
