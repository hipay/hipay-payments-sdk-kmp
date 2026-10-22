package com.hipay.card.applepay

import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The consistency rules on the subscription terms, checked before the sheet can open. `today` is fixed
 * so every date boundary is deterministic.
 */
class ApplePayRecurringTermsTest {

    private val today = HiPayDate(2026, 10, 22)
    private val tomorrow = HiPayDate(2026, 10, 23)
    private val nextMonth = HiPayDate(2026, 11, 1)

    private fun regular(
        label: String = "Monthly plan",
        amount: String = "20.00",
        interval: ApplePayRecurringInterval = ApplePayRecurringInterval.MONTH,
        intervalCount: Int = 1,
        startDate: HiPayDate? = null,
        endDate: HiPayDate? = null,
    ) = ApplePayRegularBilling(label, amount, interval, intervalCount, startDate, endDate)

    private fun terms(
        paymentDescription: String = "Premium subscription",
        regularBilling: ApplePayRegularBilling = regular(),
        trialBilling: ApplePayTrialBilling? = null,
        oneOffLines: List<ApplePayOneOffLine> = emptyList(),
        total: String? = null,
        managementURL: String = "https://shop.example/account",
        tokenNotificationURL: String = "https://shop.example/notify",
        billingAgreement: String? = null,
    ) = ApplePayRecurringTerms(
        paymentDescription,
        regularBilling,
        trialBilling,
        oneOffLines,
        total,
        managementURL,
        tokenNotificationURL,
        billingAgreement,
    )

    private fun resolve(terms: ApplePayRecurringTerms, currency: String = "EUR") =
        resolveRecurringTerms(terms, currency, today)

    /** Asserts a VALIDATION failure naming [field] first, whose message never echoes [hidden]. */
    private fun assertRejected(
        field: String,
        terms: ApplePayRecurringTerms,
        currency: String = "EUR",
        hidden: String? = null,
    ) {
        val e = assertFailsWith<HiPayException>("expected rejection naming $field") {
            resolve(terms, currency)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertTrue(
            e.message!!.startsWith("Apple Pay recurring: $field "),
            "expected $field, got: ${e.message}",
        )
        if (hidden != null) assertFalse(e.message!!.contains(hidden), "message echoes the value")
    }

    // --- Matrix: the plan shapes -----------------------------------------------------------------

    @Test
    fun simple_regularWithoutStart_totalIsTheRegularAmount() {
        val resolved = resolve(terms())
        assertTrue(resolved.oneOffLines.isEmpty())
        assertNull(resolved.trial)
        assertEquals(2000L, resolved.regular.amount.minorUnits)
        assertEquals(2, resolved.regular.amount.exponent)
        assertNull(resolved.regular.startDate)
        assertEquals(2000L, resolved.total.minorUnits)
    }

    @Test
    fun goodsPlusSubscription_totalAddsTheOneOffLine() {
        val resolved = resolve(terms(oneOffLines = listOf(ApplePayOneOffLine("Coffee machine", "200.00"))))
        assertEquals(listOf("Coffee machine"), resolved.oneOffLines.map { it.label })
        assertEquals(20000L, resolved.oneOffLines.single().amount.minorUnits)
        assertEquals(22000L, resolved.total.minorUnits)
    }

    @Test
    fun prorata_regularStartsLater_totalIsTheOneOffLineOnly() {
        val resolved = resolve(
            terms(
                regularBilling = regular(amount = "29.90", startDate = nextMonth),
                oneOffLines = listOf(ApplePayOneOffLine("Prorata", "8.50")),
            ),
        )
        assertEquals(850L, resolved.total.minorUnits)
        assertSameDay(nextMonth, resolved.regular.startDate!!)
    }

    @Test
    fun freeTrial_runsFromTodayToStart_totalIsZero() {
        val resolved = resolve(
            terms(
                regularBilling = regular(startDate = nextMonth),
                trialBilling = ApplePayTrialBilling("Free month", "0.00"),
            ),
        )
        val trial = resolved.trial!!
        assertEquals("Free month", trial.label)
        assertEquals(0L, trial.amount.minorUnits)
        assertSameDay(today, trial.startDate)
        assertSameDay(nextMonth, trial.endDate)
        assertEquals(0L, resolved.total.minorUnits)
    }

    @Test
    fun paidTrial_totalIsTheTrialAmount() {
        val resolved = resolve(
            terms(
                regularBilling = regular(startDate = nextMonth),
                trialBilling = ApplePayTrialBilling("Discovery month", "9.90"),
            ),
        )
        assertEquals(990L, resolved.trial!!.amount.minorUnits)
        assertEquals(990L, resolved.total.minorUnits)
    }

    @Test
    fun deferred_regularStartsLater_totalIsZero() {
        val resolved = resolve(terms(regularBilling = regular(startDate = nextMonth)))
        assertEquals(0L, resolved.total.minorUnits)
    }

    // --- Matrix: the total -----------------------------------------------------------------------

    @Test
    fun totalGiven_equalToExpected_isAccepted() {
        val resolved = resolve(
            terms(oneOffLines = listOf(ApplePayOneOffLine("Set-up fee", "5.00")), total = "25.00"),
        )
        assertEquals(2500L, resolved.total.minorUnits)
    }

    @Test
    fun totalGiven_differentFromExpected_isRejected() {
        assertRejected("total", terms(total = "19.99"), hidden = "19.99")
        // A forgotten line is exactly what the guard catches.
        assertRejected("total", terms(regularBilling = regular(startDate = nextMonth), total = "20.00"))
    }

    @Test
    fun totalGiven_badFormat_isRejected() {
        assertRejected("total", terms(total = "20,00"))
    }

    // --- Matrix: currencies and amounts ------------------------------------------------------------

    @Test
    fun currencies_eachAmountUsesTheIsoMinorUnit() {
        val jpy = resolve(terms(regularBilling = regular(amount = "1200")), currency = "JPY")
        assertEquals(1200L, jpy.total.minorUnits)
        assertEquals(0, jpy.total.exponent)

        val tnd = resolve(terms(regularBilling = regular(amount = "12.345")), currency = "TND")
        assertEquals(12345L, tnd.total.minorUnits)
        assertEquals(3, tnd.total.exponent)

        val eur = resolve(terms(regularBilling = regular(amount = "12.34")), currency = "EUR")
        assertEquals(1234L, eur.total.minorUnits)
        assertEquals(2, eur.total.exponent)
    }

    @Test
    fun isoMinorUnitTable_coversTheExceptions() {
        listOf("BIF", "CLP", "DJF", "GNF", "ISK", "JPY", "KMF", "KRW", "PYG", "RWF", "UGX", "UYI", "VND",
            "VUV", "XAF", "XOF", "XPF").forEach { assertEquals(0, minorUnitExponent(it), it) }
        listOf("BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND").forEach { assertEquals(3, minorUnitExponent(it), it) }
        listOf("CLF", "UYW").forEach { assertEquals(4, minorUnitExponent(it), it) }
        listOf("EUR", "USD", "GBP", "CHF").forEach { assertEquals(2, minorUnitExponent(it), it) }
    }

    @Test
    fun fourDecimalCurrency_isAccepted() {
        val clf = resolve(terms(regularBilling = regular(amount = "1.2345")), currency = "CLF")
        assertEquals(12345L, clf.total.minorUnits)
        assertEquals(4, clf.total.exponent)
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1.23456")), "UYW")
    }

    // The order amount keeps its own decimals; it matches when it is the same amount.
    @Test
    fun orderAmount_isComparedAtTheLargerScale() {
        assertTrue(orderAmountMatches("20.00", ResolvedAmount(2000, 2)))
        assertTrue(orderAmountMatches("1200.00", ResolvedAmount(1200, 0)))
        assertTrue(orderAmountMatches("12.35", ResolvedAmount(12350, 3)))
        assertTrue(orderAmountMatches("12", ResolvedAmount(1200, 2)))
        assertTrue(orderAmountMatches("0.00", ResolvedAmount(0, 2)))
        assertFalse(orderAmountMatches("19.99", ResolvedAmount(2000, 2)))
        assertFalse(orderAmountMatches("12.34", ResolvedAmount(12345, 3)))
        assertFalse(orderAmountMatches("1200.50", ResolvedAmount(1200, 0)))
        listOf("", "-1.00", "1e3", "1,00", "1.", "01.00").forEach { assertFalse(orderAmountMatches(it, ResolvedAmount(100, 2)), it) }
    }

    @Test
    fun badAmount_isRejectedNamingTheField() {
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "9.999")), hidden = "9.999")
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "3.123")))
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1200.5")), "JPY")
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "01.00")))
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1234567890.00")))
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "0.00")))
        // Never parsed as floating point: no sign, no exponent, no locale separator, no non-ASCII digit.
        listOf("", "-1.00", "+1.00", "1e2", "1,00", "1.", ".50", "1.2.3", " 1.00", "١.٠٠").forEach {
            assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = it)))
        }
    }

    // Lossless normalization: missing decimals are zeros, extra decimals are accepted only when zeros.
    @Test
    fun amounts_exactlyRepresentable_areNormalizedToMinorUnits() {
        listOf(
            Triple("TND", "3.12", 3120L),
            Triple("TND", "3.1230", 3123L),
            Triple("EUR", "12.5", 1250L),
            Triple("EUR", "12", 1200L),
            Triple("EUR", "12.000", 1200L),
            Triple("JPY", "1200.00", 1200L),
            Triple("JPY", "1200", 1200L),
        ).forEach { (currency, amount, minorUnits) ->
            val resolved = resolve(terms(regularBilling = regular(amount = amount)), currency)
            assertEquals(minorUnits, resolved.regular.amount.minorUnits, "$currency $amount")
            assertEquals(minorUnitExponent(currency), resolved.regular.amount.exponent)
        }
    }

    // Rounding is never done: an amount needing more decimals than the currency has is refused.
    @Test
    fun amounts_needingRounding_areRefusedWithoutEchoingTheValue() {
        val e = assertFailsWith<HiPayException> { resolve(terms(regularBilling = regular(amount = "3.123"))) }
        assertEquals("Apple Pay recurring: regularBilling.amount has more decimals than the currency allows", e.message)
        assertRejected("oneOffLines[0].amount", terms(oneOffLines = listOf(ApplePayOneOffLine("Fee", "1.005"))))
        assertRejected("total", terms(total = "20.001"))
        assertRejected(
            "trialBilling.amount",
            terms(regularBilling = regular(startDate = nextMonth), trialBilling = ApplePayTrialBilling("Trial", "0.5")),
            "JPY",
        )
    }

    @Test
    fun acceptedAmountBounds() {
        assertEquals(50L, resolve(terms(regularBilling = regular(amount = "0.50"))).total.minorUnits)
        assertEquals(99999999999L, resolve(terms(regularBilling = regular(amount = "999999999.99"))).total.minorUnits)
    }

    @Test
    fun trialAmount_mayBeZeroButMustBeWellFormed() {
        assertRejected(
            "trialBilling.amount",
            terms(regularBilling = regular(startDate = nextMonth), trialBilling = ApplePayTrialBilling("Trial", "-0")),
        )
    }

    @Test
    fun oneOffLines_mustBePositiveAndAtMostTen() {
        assertRejected("oneOffLines[0].amount", terms(oneOffLines = listOf(ApplePayOneOffLine("Gift", "0.00"))))
        val eleven = List(11) { ApplePayOneOffLine("Item $it", "1.00") }
        assertRejected("oneOffLines", terms(oneOffLines = eleven))
    }

    @Test
    fun oneOffLines_tenAreAccepted() {
        val ten = List(10) { ApplePayOneOffLine("Item $it", "1.00") }
        val resolved = resolve(terms(oneOffLines = ten))
        assertEquals(10, resolved.oneOffLines.size)
        assertEquals(3000L, resolved.total.minorUnits)
    }

    // --- Matrix: interval ------------------------------------------------------------------------

    @Test
    fun everyTwoWeeks_isSentAsFourteenDays() {
        val resolved = resolve(terms(regularBilling = regular(interval = ApplePayRecurringInterval.WEEK, intervalCount = 2)))
        assertEquals(ApplePayRecurringUnit.DAY, resolved.regular.unit)
        assertEquals(14, resolved.regular.count)
    }

    @Test
    fun otherIntervals_keepTheirUnitAndCount() {
        mapOf(
            ApplePayRecurringInterval.DAY to ApplePayRecurringUnit.DAY,
            ApplePayRecurringInterval.MONTH to ApplePayRecurringUnit.MONTH,
            ApplePayRecurringInterval.YEAR to ApplePayRecurringUnit.YEAR,
        ).forEach { (interval, unit) ->
            val resolved = resolve(terms(regularBilling = regular(interval = interval, intervalCount = 3)))
            assertEquals(unit, resolved.regular.unit)
            assertEquals(3, resolved.regular.count)
        }
    }

    @Test
    fun intervalCount_outOfRange_isRejected() {
        assertRejected("regularBilling.intervalCount", terms(regularBilling = regular(intervalCount = 0)))
        assertRejected("regularBilling.intervalCount", terms(regularBilling = regular(intervalCount = 1000)))
    }

    // --- Matrix: dates ---------------------------------------------------------------------------

    @Test
    fun badDates_areRejectedNamingTheField() {
        assertRejected("regularBilling.startDate", terms(regularBilling = regular(startDate = today)))
        assertRejected("trialBilling", terms(trialBilling = ApplePayTrialBilling("Trial", "0.00")))
        assertRejected(
            "regularBilling.endDate",
            terms(regularBilling = regular(startDate = nextMonth, endDate = nextMonth)),
        )
        assertRejected("regularBilling.endDate", terms(regularBilling = regular(endDate = today)))
        assertRejected("regularBilling.startDate", terms(regularBilling = regular(startDate = HiPayDate(2027, 2, 30))))
        assertRejected("regularBilling.startDate", terms(regularBilling = regular(startDate = HiPayDate(2027, 2, 29))))
        assertRejected("regularBilling.startDate", terms(regularBilling = regular(startDate = HiPayDate(2027, 13, 1))))
        assertRejected("regularBilling.startDate", terms(regularBilling = regular(startDate = HiPayDate(2027, 1, 0))))
        assertRejected("regularBilling.endDate", terms(regularBilling = regular(endDate = HiPayDate(2126, 10, 23))))
    }

    // From 29 February, the horizon is 28 February a hundred years later when that year is common.
    @Test
    fun horizon_fromALeapDay_fallsBackToThe28th() {
        val leapToday = HiPayDate(2028, 2, 29)
        val fromLeapDay = { end: HiPayDate ->
            resolveRecurringTerms(terms(regularBilling = regular(endDate = end)), "EUR", leapToday)
        }
        fromLeapDay(HiPayDate(2128, 2, 28))
        fromLeapDay(HiPayDate(2128, 2, 29)) // 2128 is a leap year
        val centuryToday = HiPayDate(2000, 2, 29)
        val fromCentury = { end: HiPayDate ->
            resolveRecurringTerms(terms(regularBilling = regular(endDate = end)), "EUR", centuryToday)
        }
        fromCentury(HiPayDate(2100, 2, 28))
        val e = assertFailsWith<HiPayException> { fromCentury(HiPayDate(2100, 3, 1)) }
        assertTrue(e.message!!.startsWith("Apple Pay recurring: regularBilling.endDate "))
    }

    @Test
    fun acceptedDateBounds() {
        resolve(terms(regularBilling = regular(startDate = HiPayDate(2028, 2, 29))))
        resolve(terms(regularBilling = regular(startDate = tomorrow)))
        resolve(terms(regularBilling = regular(endDate = HiPayDate(2126, 10, 22))))
        resolve(terms(regularBilling = regular(startDate = tomorrow, endDate = HiPayDate(2026, 10, 24))))
    }

    // Gregorian leap rule: every 4 years, except centuries, except every 400 years.
    @Test
    fun leapYears_followTheGregorianRule() {
        assertFalse(HiPayDate(1900, 2, 29).isValid())
        assertTrue(HiPayDate(2000, 2, 29).isValid())
        assertTrue(HiPayDate(2028, 2, 29).isValid())
        assertFalse(HiPayDate(2027, 2, 29).isValid())
        assertTrue(HiPayDate(2027, 2, 28).isValid())
    }

    // --- Matrix: texts ---------------------------------------------------------------------------

    @Test
    fun badTexts_areRejectedNamingTheField() {
        assertRejected("paymentDescription", terms(paymentDescription = "  "))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Monthly\nplan")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan \u202Egnp")), hidden = "gnp")
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u200F")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u202A")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u2066")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u2069")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u2028")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan\u061C")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "Plan \uD83D")))
        assertRejected("regularBilling.label", terms(regularBilling = regular(label = "\uDE00 Plan")))
        listOf("\u200B", "\u2060", "\uFEFF", " \u200B\t").forEach {
            val e = assertFailsWith<HiPayException> { resolve(terms(regularBilling = regular(label = it))) }
            assertEquals("Apple Pay recurring: regularBilling.label is required", e.message)
        }
        assertRejected("paymentDescription", terms(paymentDescription = "a".repeat(201)))
        assertRejected("billingAgreement", terms(billingAgreement = "a".repeat(501)))
        assertRejected("billingAgreement", terms(billingAgreement = "Terms\u2029apply"))
        assertRejected("trialBilling.label", terms(regularBilling = regular(startDate = nextMonth), trialBilling = ApplePayTrialBilling("", "0.00")))
        assertRejected("oneOffLines[1].label", terms(oneOffLines = listOf(ApplePayOneOffLine("Fee", "1.00"), ApplePayOneOffLine("A\tB", "1.00"))))
    }

    @Test
    fun acceptedTextBounds() {
        val resolved = resolve(
            terms(
                paymentDescription = "a".repeat(200),
                regularBilling = regular(label = "Abonnement \uD83C\uDF81"),
                billingAgreement = "Line one\nLine two\r\n" + "a".repeat(481),
            ),
        )
        assertEquals(500, resolved.billingAgreement!!.length)
        assertEquals("Abonnement \uD83C\uDF81", resolved.regular.label)
        resolve(terms(paymentDescription = "اشتراك شهري"))
    }

    // The agreement is optional: an empty one is absent, not missing.
    @Test
    fun emptyAgreement_isTreatedAsAbsent() {
        assertNull(resolve(terms(billingAgreement = "")).billingAgreement)
        assertRejected("billingAgreement", terms(billingAgreement = "\u200B"))
    }

    // Any script and emoji: ZWJ sequences, flags, variation selectors, combining accents, zero-width.
    @Test
    fun acceptedUnicode() {
        listOf(
            "Famille \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
            "France \uD83C\uDDEB\uD83C\uDDF7",
            "Love \u2764\uFE0F",
            "Cafe\u0301",
            "Zero\u200Bwidth",
            "日本語プラン",
        ).forEach { label ->
            assertEquals(label, resolve(terms(regularBilling = regular(label = label))).regular.label)
        }
    }

    // --- Matrix: URLs ----------------------------------------------------------------------------

    @Test
    fun badUrls_areRejectedNamingTheField() {
        listOf(
            "http://shop.example/account",
            "https://",
            "https:///account",
            "https://user:pass@shop.example/account",
            "https://shop.example/my account",
            "https://boutique-é.fr/account",
            "https://shop.example/" + "a".repeat(2048),
            "https://shop.example:port/",
            "https://./",
            "https://-.-/",
            "https://a..b/",
            "https://[::1]/",
            "https://a:0/",
            "https://a:99999/",
            "https://a/x[1]",
            "https://a/#x#y",
            "https://shop.example/%zz",
            "shop.example/account",
        ).forEach { assertRejected("managementURL", terms(managementURL = it)) }
        assertRejected("tokenNotificationURL", terms(tokenNotificationURL = ""))
        assertRejected("tokenNotificationURL", terms(tokenNotificationURL = "ftp://shop.example"), hidden = "ftp")
    }

    @Test
    fun acceptedUrls() {
        listOf(
            "HTTPS://Shop.fr",
            "https://a:8443/p?q=1#f",
            "https://a:65535/",
            "https://shop.example:8443/account?id=1&lang=fr#top",
            "https://xn--boutique--9ra.fr/account",
            "https://shop.example/a%20b",
            "https://shop.example/" + "a".repeat(2048 - "https://shop.example/".length),
        ).forEach { resolve(terms(managementURL = it)) }
    }

    // --- Check order and message hygiene ---------------------------------------------------------

    // Several faults at once: the first one in declaration order is the one reported.
    @Test
    fun checksRunInDeclarationOrder() {
        val allWrong = terms(
            paymentDescription = "",
            regularBilling = regular(label = "", amount = "0.00", intervalCount = 0, startDate = today),
            trialBilling = ApplePayTrialBilling("", "x"),
            oneOffLines = listOf(ApplePayOneOffLine("", "0")),
            total = "x",
            managementURL = "x",
            tokenNotificationURL = "x",
            billingAgreement = "\u202E",
        )
        assertRejected("paymentDescription", allWrong)
        assertRejected("regularBilling.label", allWrong.copy(paymentDescription = "Plan"))
        val labelled = allWrong.copy(paymentDescription = "Plan", regularBilling = regular(amount = "0.00", intervalCount = 0, startDate = today))
        assertRejected("regularBilling.amount", labelled)
        assertRejected("regularBilling.intervalCount", labelled.copy(regularBilling = regular(intervalCount = 0, startDate = today)))
        assertRejected("regularBilling.startDate", labelled.copy(regularBilling = regular(startDate = today)))
        val regularOk = labelled.copy(regularBilling = regular(startDate = nextMonth))
        assertRejected("trialBilling.label", regularOk)
        assertRejected("trialBilling.amount", regularOk.copy(trialBilling = ApplePayTrialBilling("Trial", "x")))
        val trialOk = regularOk.copy(trialBilling = ApplePayTrialBilling("Trial", "0.00"))
        assertRejected("oneOffLines[0].label", trialOk)
        val linesOk = trialOk.copy(oneOffLines = emptyList())
        assertRejected("total", linesOk)
        assertRejected("managementURL", linesOk.copy(total = null))
        assertRejected("tokenNotificationURL", linesOk.copy(total = null, managementURL = "https://shop.example"))
        assertRejected(
            "billingAgreement",
            linesOk.copy(total = null, managementURL = "https://shop.example", tokenNotificationURL = "https://shop.example"),
        )
    }

    private fun ApplePayRecurringTerms.copy(
        paymentDescription: String = this.paymentDescription,
        regularBilling: ApplePayRegularBilling = this.regularBilling,
        trialBilling: ApplePayTrialBilling? = this.trialBilling,
        oneOffLines: List<ApplePayOneOffLine> = this.oneOffLines,
        total: String? = this.total,
        managementURL: String = this.managementURL,
        tokenNotificationURL: String = this.tokenNotificationURL,
        billingAgreement: String? = this.billingAgreement,
    ) = terms(paymentDescription, regularBilling, trialBilling, oneOffLines, total, managementURL, tokenNotificationURL, billingAgreement)

    private fun assertSameDay(expected: HiPayDate, actual: HiPayDate) {
        assertEquals(listOf(expected.year, expected.month, expected.day), listOf(actual.year, actual.month, actual.day))
    }
}
