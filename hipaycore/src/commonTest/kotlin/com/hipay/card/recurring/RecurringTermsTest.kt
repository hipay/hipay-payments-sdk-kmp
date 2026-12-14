package com.hipay.card.recurring

import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The subscription terms per plan type, checked before the sheet can open. `today` is fixed at the
 * acceptance criteria's date, so every date boundary and computed date is deterministic. The terms
 * default to the acceptance criteria's background.
 */
class RecurringTermsTest {

    private val today = "2026-10-20"

    private fun regular(
        label: String = "Abonnement Demo HiPay",
        amount: String = "9.99",
        interval: RecurringInterval = RecurringInterval.MONTH,
        intervalCount: Int = 1,
        startDate: String? = null,
        endDate: String? = null,
    ) = RecurringBilling(label, amount, interval, intervalCount, startDate, endDate)

    private fun trial(
        label: String = "Abonnement Demo HiPay (trial)",
        amount: String = "0",
        interval: RecurringInterval = RecurringInterval.MONTH,
        intervalCount: Int = 1,
    ) = TrialBilling(label, amount, interval, intervalCount)

    private fun terms(
        plan: RecurringPlan = RecurringPlan.SIMPLE,
        paymentDescription: String = "Abonnement Demo HiPay",
        regularBilling: RecurringBilling = regular(),
        trialBilling: TrialBilling? = null,
        managementURL: String = "https://demo.hipay.com/abonnement",
        tokenNotificationURL: String = "https://demo.hipay.com/notify",
        billingAgreement: String? = "You will be charged 9.99 EUR every month. Cancel anytime.",
    ) = RecurringTerms(
        plan, paymentDescription, regularBilling, trialBilling, managementURL, tokenNotificationURL, billingAgreement,
    )

    private fun trialTerms(trialBilling: TrialBilling? = trial(), regularBilling: RecurringBilling = regular()) =
        terms(plan = RecurringPlan.TRIAL, trialBilling = trialBilling, regularBilling = regularBilling)

    private fun resolve(terms: RecurringTerms, currency: String = "EUR", on: String = today) =
        resolveRecurringTerms(terms, currency, on)

    /** Asserts a VALIDATION failure naming [field] first, whose message never echoes [hidden]. */
    private fun assertRejected(
        field: String,
        terms: RecurringTerms,
        currency: String = "EUR",
        hidden: String? = null,
    ) {
        val e = assertFailsWith<HiPayException>("expected rejection naming $field") { resolve(terms, currency) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertTrue(e.message!!.startsWith("Apple Pay recurring: $field "), "expected $field, got: ${e.message}")
        if (hidden != null) assertFalse(e.message!!.contains(hidden), "message echoes the value")
    }

    private fun assertMessage(expected: String, terms: RecurringTerms) {
        assertEquals("Apple Pay recurring: $expected", assertFailsWith<HiPayException> { resolve(terms) }.message)
    }

    private fun assertDay(expected: HiPayDate, actual: HiPayDate?) {
        val date = actual ?: error("expected $expected, got no date")
        assertEquals(listOf(expected.year, expected.month, expected.day), listOf(date.year, date.month, date.day))
    }

    // --- Sheet of a plan without trial (one test per Examples row) -------------------------------

    @Test
    fun sheet_simple_startsNow_totalIsTheRegularAmount() {
        val resolved = resolve(terms())
        assertNull(resolved.trial)
        assertEquals(999L, resolved.regular.amount.minorUnits)
        assertEquals(RecurringUnit.MONTH, resolved.regular.unit)
        assertEquals(1, resolved.regular.count)
        assertNull(resolved.regular.startDate)
        assertNull(resolved.regular.endDate)
        assertEquals(999L, resolved.total.minorUnits)
    }

    @Test
    fun sheet_deferred_startsOnTheStartDate_totalIsZero() {
        val resolved = resolve(terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-15")))
        assertDay(HiPayDate(2026, 11, 15), resolved.regular.startDate)
        assertNull(resolved.regular.endDate)
        assertEquals(0L, resolved.total.minorUnits)
    }

    @Test
    fun sheet_boundedImmediate_startsNowUntilTheEndDate_totalIsTheRegularAmount() {
        val resolved = resolve(terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(endDate = "2027-09-20")))
        assertNull(resolved.regular.startDate)
        assertDay(HiPayDate(2027, 9, 20), resolved.regular.endDate)
        assertEquals(999L, resolved.total.minorUnits)
    }

    @Test
    fun sheet_boundedFuture_runsFromStartToEnd_totalIsZero() {
        val resolved = resolve(
            terms(
                plan = RecurringPlan.BOUNDED,
                regularBilling = regular(startDate = "2026-11-15", endDate = "2027-10-15"),
            ),
        )
        assertDay(HiPayDate(2026, 11, 15), resolved.regular.startDate)
        assertDay(HiPayDate(2027, 10, 15), resolved.regular.endDate)
        assertEquals(0L, resolved.total.minorUnits)
    }

    // The end of the subscription is excluded: twelve monthly payments from 17 December end a year later.
    @Test
    fun bounded_twelveMonthlyPayments_endOneYearAfterTheStart() {
        val resolved = resolve(
            terms(
                plan = RecurringPlan.BOUNDED,
                regularBilling = regular(startDate = "2026-12-17", endDate = "2027-12-17"),
            ),
        )
        assertDay(HiPayDate(2026, 12, 17), resolved.regular.startDate)
        assertDay(HiPayDate(2027, 12, 17), resolved.regular.endDate)
    }

    // --- Sheet of a trial plan (one test per Examples row) ---------------------------------------

    private fun assertTrialSheet(amount: String, totalMinorUnits: Long) {
        val resolved = resolve(trialTerms(trialBilling = trial(amount = amount)))
        val trial = resolved.trial ?: error("no trial")
        assertEquals("Abonnement Demo HiPay (trial)", trial.label)
        assertEquals(RecurringUnit.MONTH, trial.unit)
        assertEquals(1, trial.count)
        assertDay(HiPayDate(2026, 10, 20), trial.startDate)
        assertDay(HiPayDate(2026, 11, 20), trial.endDate)
        assertDay(HiPayDate(2026, 11, 20), resolved.regular.startDate)
        assertEquals(RecurringUnit.MONTH, resolved.regular.unit)
        assertEquals(999L, resolved.regular.amount.minorUnits)
        assertEquals(totalMinorUnits, trial.amount.minorUnits)
        assertEquals(totalMinorUnits, resolved.total.minorUnits)
    }

    @Test
    fun sheet_trialFree_startsTheRegularBillingAfterOneMonth_totalIsZero() = assertTrialSheet("0", 0L)

    @Test
    fun sheet_trialPaid_startsTheRegularBillingAfterOneMonth_totalIsTheTrialAmount() = assertTrialSheet("1.00", 100L)

    @Test
    fun trial_inWeeksOrDays_carriesItsOwnDurationAndComputesTheStart() {
        val weeks = resolve(trialTerms(trialBilling = trial(interval = RecurringInterval.WEEK, intervalCount = 2)))
        assertEquals(RecurringUnit.DAY, weeks.trial!!.unit)
        assertEquals(14, weeks.trial!!.count)
        assertDay(HiPayDate(2026, 11, 3), weeks.regular.startDate)
        val days = resolve(trialTerms(trialBilling = trial(interval = RecurringInterval.DAY, intervalCount = 12)))
        assertDay(HiPayDate(2026, 11, 1), days.regular.startDate)
    }

    @Test
    fun trial_withAnEndDate_atLeastOneIntervalAfterTheComputedStart() {
        resolve(trialTerms(regularBilling = regular(endDate = "2026-12-20")))
        assertMessage(
            "regularBilling.endDate must be at least one interval after regularBilling.startDate",
            trialTerms(regularBilling = regular(endDate = "2026-12-19")),
        )
    }

    // --- Interval in weeks ------------------------------------------------------------------------

    @Test
    fun interval_twoWeeks_isSentAsFourteenDays() {
        val resolved = resolve(terms(regularBilling = regular(interval = RecurringInterval.WEEK, intervalCount = 2)))
        assertEquals(RecurringUnit.DAY, resolved.regular.unit)
        assertEquals(14, resolved.regular.count)
        assertNull(resolved.regular.startDate)
    }

    @Test
    fun interval_otherUnits_keepTheirUnitAndCount() {
        mapOf(
            RecurringInterval.DAY to RecurringUnit.DAY,
            RecurringInterval.MONTH to RecurringUnit.MONTH,
            RecurringInterval.YEAR to RecurringUnit.YEAR,
        ).forEach { (interval, unit) ->
            val resolved = resolve(terms(regularBilling = regular(interval = interval, intervalCount = 999)))
            assertEquals(unit, resolved.regular.unit)
            assertEquals(999, resolved.regular.count)
        }
    }

    // --- Invalid parameter (one test per Examples row) -------------------------------------------

    @Test
    fun invalid_simple_paymentDescriptionEmpty() = assertMessage("paymentDescription is required", terms(paymentDescription = ""))

    @Test
    fun invalid_simple_regularLabelEmpty() =
        assertMessage("regularBilling.label is required", terms(regularBilling = regular(label = "")))

    @Test
    fun invalid_simple_regularAmountZero() =
        assertMessage("regularBilling.amount must be greater than zero", terms(regularBilling = regular(amount = "0")))

    @Test
    fun invalid_simple_regularAmountThreeDecimalsInEur() = assertMessage(
        "regularBilling.amount has more decimals than the currency allows",
        terms(regularBilling = regular(amount = "9.999")),
    )

    @Test
    fun invalid_simple_regularAmountDecimalsInJpy() =
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1.5")), currency = "JPY")

    @Test
    fun invalid_simple_regularIntervalCountZero() = assertMessage(
        "regularBilling.intervalCount must be at least 1",
        terms(regularBilling = regular(intervalCount = 0)),
    )

    @Test
    fun invalid_simple_startDateNotExpected() = assertMessage(
        "regularBilling.startDate is not expected for this plan",
        terms(regularBilling = regular(startDate = "2026-11-15")),
    )

    @Test
    fun invalid_simple_endDateNotExpected() = assertMessage(
        "regularBilling.endDate is not expected for this plan",
        terms(regularBilling = regular(endDate = "2027-09-20")),
    )

    @Test
    fun invalid_simple_trialNotExpected() =
        assertMessage("trialBilling is not expected for this plan", terms(trialBilling = trial()))

    @Test
    fun invalid_simple_managementUrlMissing() = assertMessage("managementURL is required", terms(managementURL = ""))

    @Test
    fun invalid_simple_managementUrlHttp() =
        assertRejected("managementURL", terms(managementURL = "http://demo.hipay.com"), hidden = "demo.hipay.com")

    @Test
    fun invalid_simple_tokenNotificationUrlMissing() =
        assertMessage("tokenNotificationURL is required", terms(tokenNotificationURL = ""))

    @Test
    fun invalid_simple_tokenNotificationUrlNotAUrl() =
        assertRejected("tokenNotificationURL", terms(tokenNotificationURL = "pas une url"), hidden = "pas une url")

    @Test
    fun invalid_simple_billingAgreementOver500() = assertMessage(
        "billingAgreement must be at most 500 characters",
        terms(billingAgreement = "a".repeat(501)),
    )

    @Test
    fun invalid_deferred_startDateMissing() = assertMessage(
        "regularBilling.startDate is required for this plan",
        terms(plan = RecurringPlan.DEFERRED),
    )

    @Test
    fun invalid_deferred_startDateToday() = assertMessage(
        "regularBilling.startDate must be after today",
        terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = today)),
    )

    @Test
    fun invalid_deferred_endDateNotExpected() = assertMessage(
        "regularBilling.endDate is not expected for this plan",
        terms(
            plan = RecurringPlan.DEFERRED,
            regularBilling = regular(startDate = "2026-11-15", endDate = "2027-09-20"),
        ),
    )

    @Test
    fun invalid_bounded_endDateMissing() = assertMessage(
        "regularBilling.endDate is required for this plan",
        terms(plan = RecurringPlan.BOUNDED),
    )

    @Test
    fun invalid_bounded_endDateLessThanOneIntervalAfterToday() = assertMessage(
        "regularBilling.endDate must be at least one interval after today",
        terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(endDate = "2026-11-10")),
    )

    @Test
    fun invalid_bounded_endDateLessThanOneIntervalAfterTheStart() = assertMessage(
        "regularBilling.endDate must be at least one interval after regularBilling.startDate",
        terms(
            plan = RecurringPlan.BOUNDED,
            regularBilling = regular(startDate = "2026-11-15", endDate = "2026-12-01"),
        ),
    )

    @Test
    fun invalid_trial_trialMissing() =
        assertMessage("trialBilling is required for this plan", trialTerms(trialBilling = null))

    @Test
    fun invalid_trial_trialLabelEmpty() =
        assertMessage("trialBilling.label is required", trialTerms(trialBilling = trial(label = "")))

    @Test
    fun invalid_trial_trialAmountNegative() =
        assertRejected("trialBilling.amount", trialTerms(trialBilling = trial(amount = "-1")), hidden = "-1")

    @Test
    fun invalid_trial_trialIntervalCountZero() = assertMessage(
        "trialBilling.intervalCount must be at least 1",
        trialTerms(trialBilling = trial(intervalCount = 0)),
    )

    @Test
    fun invalid_trial_startDateNotExpected() = assertMessage(
        "regularBilling.startDate is not expected for this plan",
        trialTerms(regularBilling = regular(startDate = "2026-11-20")),
    )

    // --- Plan rules: trials, start dates, end dates ---------------------------------------------

    // A trial sets the start date and the total: on deferred or bounded it would override the merchant's.
    @Test
    fun trial_onDeferredOrBounded_isNotExpected() {
        assertMessage(
            "trialBilling is not expected for this plan",
            terms(RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-15"), trialBilling = trial()),
        )
        assertMessage(
            "trialBilling is not expected for this plan",
            terms(RecurringPlan.BOUNDED, regularBilling = regular(endDate = "2027-09-20"), trialBilling = trial()),
        )
    }

    @Test
    fun startDate_todayOrInThePast_isRefusedOnEveryPlanThatTakesIt() {
        val yesterday = "2026-10-19"
        val end = "2027-09-20"
        assertMessage(
            "regularBilling.startDate must be after today",
            terms(RecurringPlan.BOUNDED, regularBilling = regular(startDate = today, endDate = end)),
        )
        assertMessage(
            "regularBilling.startDate must be after today",
            terms(RecurringPlan.DEFERRED, regularBilling = regular(startDate = yesterday)),
        )
        assertMessage(
            "regularBilling.startDate must be after today",
            terms(RecurringPlan.BOUNDED, regularBilling = regular(startDate = yesterday, endDate = end)),
        )
    }

    @Test
    fun endDate_invalidCalendarDate_isRefused() {
        listOf("2027-02-30", "2027-02-29", "2027-13-01", "2027-04-31").forEach {
            assertMessage(
                "regularBilling.endDate must be a valid calendar date",
                terms(RecurringPlan.BOUNDED, regularBilling = regular(endDate = it)),
            )
        }
        assertMessage(
            "regularBilling.endDate must be a valid calendar date",
            trialTerms(regularBilling = regular(endDate = "2027-02-30")),
        )
    }

    // One interval is intervalCount units, not one unit.
    @Test
    fun endDate_oneIntervalSpansTheIntervalCount() {
        val bounded = { interval: RecurringInterval, count: Int, end: String ->
            terms(RecurringPlan.BOUNDED, regularBilling = regular(interval = interval, intervalCount = count, endDate = end))
        }
        assertMessage(
            "regularBilling.endDate must be at least one interval after today",
            bounded(RecurringInterval.MONTH, 3, "2027-01-19"),
        )
        resolve(bounded(RecurringInterval.MONTH, 3, "2027-01-20"))
        assertMessage(
            "regularBilling.endDate must be at least one interval after today",
            bounded(RecurringInterval.WEEK, 2, "2026-11-02"),
        )
        resolve(bounded(RecurringInterval.WEEK, 2, "2026-11-03"))
    }

    // The currency code arrives as the host wrote it.
    @Test
    fun currency_inLowerCase_usesItsIsoDecimals() {
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1.5")), currency = "jpy")
        val tnd = resolve(terms(regularBilling = regular(amount = "12.345")), currency = "tnd")
        assertEquals(12345L, tnd.regular.amount.minorUnits)
        assertEquals(3, tnd.regular.amount.exponent)
        assertEquals(3, tnd.total.exponent)
        assertEquals("TND", tnd.currency)
    }

    // --- Accepted bounds of the plan rules -------------------------------------------------------

    @Test
    fun bounded_endDateExactlyOneIntervalAfter_isAccepted() {
        resolve(terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(endDate = "2026-11-20")))
        resolve(
            terms(
                plan = RecurringPlan.BOUNDED,
                regularBilling = regular(startDate = "2026-11-15", endDate = "2026-12-15"),
            ),
        )
        // Weekly: one interval is seven days.
        val weekly = regular(interval = RecurringInterval.WEEK, intervalCount = 1, endDate = "2026-10-27")
        resolve(terms(plan = RecurringPlan.BOUNDED, regularBilling = weekly))
        assertRejected(
            "regularBilling.endDate",
            terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(interval = RecurringInterval.WEEK, endDate = "2026-10-26")),
        )
    }

    @Test
    fun startDate_tomorrow_isAccepted() {
        resolve(terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-10-21")))
    }

    @Test
    fun intervalCount_noUpperBound_beyondTheOverflowGuard() {
        val resolved = resolve(terms(regularBilling = regular(interval = RecurringInterval.WEEK, intervalCount = 306783378)))
        assertEquals(2147483646, resolved.regular.count)
        assertMessage(
            "regularBilling.intervalCount is too large",
            terms(regularBilling = regular(interval = RecurringInterval.WEEK, intervalCount = 306783379)),
        )
        assertMessage("trialBilling.intervalCount is too large", trialTerms(trial(intervalCount = Int.MAX_VALUE)))
        resolve(trialTerms(trial(interval = RecurringInterval.YEAR, intervalCount = 1000)))
    }

    // --- Calendar arithmetic ---------------------------------------------------------------------

    @Test
    fun calendar_monthEnd_clampsToTheLastDayOfTheMonth() {
        assertDay(HiPayDate(2027, 2, 28), HiPayDate(2027, 1, 31).plus(RecurringInterval.MONTH, 1))
        assertDay(HiPayDate(2028, 2, 29), HiPayDate(2028, 1, 31).plus(RecurringInterval.MONTH, 1))
        assertDay(HiPayDate(2026, 11, 30), HiPayDate(2026, 10, 31).plus(RecurringInterval.MONTH, 1))
        assertDay(HiPayDate(2029, 2, 28), HiPayDate(2028, 2, 29).plus(RecurringInterval.YEAR, 1))
        assertDay(HiPayDate(2032, 2, 29), HiPayDate(2028, 2, 29).plus(RecurringInterval.YEAR, 4))
        assertDay(HiPayDate(2027, 1, 20), HiPayDate(2026, 10, 20).plus(RecurringInterval.MONTH, 3))
        assertDay(HiPayDate(2028, 1, 31), HiPayDate(2027, 1, 31).plus(RecurringInterval.MONTH, 12))
    }

    @Test
    fun calendar_daysAndWeeks_areExact() {
        assertDay(HiPayDate(2026, 11, 3), HiPayDate(2026, 10, 20).plus(RecurringInterval.WEEK, 2))
        assertDay(HiPayDate(2027, 1, 1), HiPayDate(2026, 12, 31).plus(RecurringInterval.DAY, 1))
        assertDay(HiPayDate(2028, 3, 1), HiPayDate(2028, 2, 28).plus(RecurringInterval.DAY, 2))
        assertDay(HiPayDate(2100, 3, 1), HiPayDate(2100, 2, 28).plus(RecurringInterval.DAY, 1))
        assertDay(HiPayDate(2000, 2, 29), HiPayDate(2000, 2, 28).plus(RecurringInterval.DAY, 1))
        assertDay(HiPayDate(2054, 3, 7), HiPayDate(2026, 10, 20).plus(RecurringInterval.DAY, 10000))
    }

    // Day by day over two centuries, the next day is always the valid successor.
    @Test
    fun calendar_dayByDay_neverSkipsOrRepeatsADate() {
        var date = HiPayDate(2000, 1, 1)
        repeat(73049) {
            val next = assertNotNull(date.plus(RecurringInterval.DAY, 1))
            assertTrue(next.isValid())
            val expected = when {
                date.day < daysIn(date) -> listOf(date.year, date.month, date.day + 1)
                date.month < 12 -> listOf(date.year, date.month + 1, 1)
                else -> listOf(date.year + 1, 1, 1)
            }
            assertEquals(expected, listOf(next.year, next.month, next.day))
            date = next
        }
        assertDay(HiPayDate(2200, 1, 1), date)
    }

    private fun daysIn(date: HiPayDate) = (31 downTo 28).first { HiPayDate(date.year, date.month, it).isValid() }

    @Test
    fun calendar_trialFromTheThirtyFirst_endsOnTheLastDayOfTheNextMonth() {
        val resolved = resolve(trialTerms(), on = "2027-01-31")
        assertDay(HiPayDate(2027, 2, 28), resolved.regular.startDate)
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

    @Test
    fun badDates_areRejectedNamingTheField() {
        val deferred = { start: String -> terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = start)) }
        assertMessage("regularBilling.startDate must be a valid calendar date", deferred("2027-02-30"))
        assertMessage("regularBilling.startDate must be a valid calendar date", deferred("2027-02-29"))
        assertMessage("regularBilling.startDate must be a valid calendar date", deferred("2027-13-01"))
        assertMessage("regularBilling.startDate must be a valid calendar date", deferred("2027-01-00"))
        resolve(deferred("2028-02-29"))
        resolve(deferred("3026-10-21")) // no horizon: any future date

    }

    // Technical guard: past the last representable year, plus() has no date; the latest year a date
    // string can carry still resolves, and is refused by name.
    @Test
    fun endDate_whenOneIntervalAfterTheStartOverflows_isRejected() {
        val start = HiPayDate(Int.MAX_VALUE, 12, 1)
        assertNull(start.plus(RecurringInterval.MONTH, 1))
        assertNull(HiPayDate(Int.MAX_VALUE, 12, 31).plus(RecurringInterval.DAY, 1))
        assertMessage(
            "regularBilling.endDate must be at least one interval after regularBilling.startDate",
            terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(startDate = "9999-12-01", endDate = "9999-12-31")),
        )
    }

    // --- Date strings and the reference date ------------------------------------------------------

    // Dates are YYYY-MM-DD strings; anything else is refused by name, without echoing the value.
    @Test
    fun malformedDates_areRejectedNamingTheField() {
        listOf("2026-11-5", "26-11-15", "2026/11/15", "2026-11-15T00:00", " 2026-11-15", "2026-1a-15", "", "15-11-2026")
            .forEach { value ->
                val deferred = terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = value))
                assertMessage("regularBilling.startDate must be a YYYY-MM-DD date", deferred)
                val bounded = terms(plan = RecurringPlan.BOUNDED, regularBilling = regular(endDate = value))
                assertMessage("regularBilling.endDate must be a YYYY-MM-DD date", bounded)
            }
        assertRejected("regularBilling.startDate", terms(RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-1x")), hidden = "1x")
    }

    @Test
    fun referenceDate_malformedOrInvalid_isRejectedFirst() {
        listOf("2026-10-2", "20261020", "2026-10-20 ", "").forEach { value ->
            val e = assertFailsWith<HiPayException> { resolve(terms(paymentDescription = ""), on = value) }
            assertEquals(HiPayErrorCode.VALIDATION, e.code)
            assertEquals("Apple Pay recurring: referenceDate must be a YYYY-MM-DD date", e.message)
        }
        val e = assertFailsWith<HiPayException> { resolve(terms(), on = "2027-02-29") }
        assertEquals("Apple Pay recurring: referenceDate must be a valid calendar date", e.message)
    }

    // The reference date is the only "today": the trial end and the date checks follow it, whatever
    // the device clock says.
    @Test
    fun referenceDate_isTheOnlyToday() {
        assertDay(HiPayDate(2031, 2, 1), resolve(trialTerms(), on = "2031-01-01").regular.startDate)
        val deferred = terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-15"))
        resolve(deferred, on = "2026-11-14")
        val e = assertFailsWith<HiPayException> { resolve(deferred, on = "2026-11-15") }
        assertEquals("Apple Pay recurring: regularBilling.startDate must be after today", e.message)
    }

    // --- Amount due -------------------------------------------------------------------------------

    // The total due today in the currency's own decimals, as the result reports it.
    @Test
    fun amountDue_isFormattedWithTheCurrencyDecimals() {
        assertEquals("9.99", resolve(terms()).total.toDecimalString())
        assertEquals("1.00", resolve(trialTerms(trialBilling = trial(amount = "1"))).total.toDecimalString())
        assertEquals("0.00", resolve(trialTerms()).total.toDecimalString())
        val deferred = terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-15"))
        assertEquals("0.00", resolve(deferred).total.toDecimalString())
        val boundedFuture = terms(
            plan = RecurringPlan.BOUNDED,
            regularBilling = regular(startDate = "2026-11-15", endDate = "2027-10-15"),
        )
        assertEquals("0.00", resolve(boundedFuture).total.toDecimalString())
        assertEquals("1200", resolve(terms(regularBilling = regular(amount = "1200")), currency = "JPY").total.toDecimalString())
        assertEquals("12.345", resolve(terms(regularBilling = regular(amount = "12.345")), currency = "TND").total.toDecimalString())
        assertEquals("0.05", ResolvedAmount(5, 2).toDecimalString())
        assertEquals("0.001", ResolvedAmount(1, 3).toDecimalString())
    }

    // --- Amounts ---------------------------------------------------------------------------------

    @Test
    fun isoMinorUnitTable_coversTheExceptions() {
        listOf("BIF", "CLP", "DJF", "GNF", "ISK", "JPY", "KMF", "KRW", "PYG", "RWF", "UGX", "UYI", "VND",
            "VUV", "XAF", "XOF", "XPF").forEach { assertEquals(0, minorUnitExponent(it), it) }
        listOf("BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND").forEach { assertEquals(3, minorUnitExponent(it), it) }
        listOf("CLF", "UYW").forEach { assertEquals(4, minorUnitExponent(it), it) }
        listOf("EUR", "USD", "GBP", "CHF").forEach { assertEquals(2, minorUnitExponent(it), it) }
    }

    // At most the currency's decimals; fewer are padded with zeros.
    @Test
    fun amounts_withinTheCurrencyDecimals_areNormalizedToMinorUnits() {
        listOf(
            Triple("TND", "3.12", 3120L),
            Triple("KWD", "12.345", 12345L),
            Triple("CLF", "1.2345", 12345L),
            Triple("EUR", "12.5", 1250L),
            Triple("EUR", "12", 1200L),
            Triple("EUR", "0.50", 50L),
            Triple("EUR", "999999999.99", 99999999999L),
            Triple("EUR", "01.00", 100L),
            Triple("EUR", "1234567890.00", 123456789000L),
            Triple("EUR", "92233720368547758.07", Long.MAX_VALUE),
            Triple("JPY", "1200", 1200L),
        ).forEach { (currency, amount, minorUnits) ->
            val resolved = resolve(terms(regularBilling = regular(amount = amount)), currency)
            assertEquals(minorUnits, resolved.regular.amount.minorUnits, "$currency $amount")
            assertEquals(minorUnitExponent(currency), resolved.regular.amount.exponent)
            assertEquals(minorUnits, resolved.total.minorUnits)
        }
    }

    // More decimals than the currency has are refused, even zeros: never rounded, never floating point.
    @Test
    fun amounts_malformedOrWithTooManyDecimals_areRefused() {
        listOf("EUR" to "12.000", "JPY" to "1200.00", "TND" to "3.1230", "EUR" to "9.990").forEach { (currency, amount) ->
            val e = assertFailsWith<HiPayException>("$currency $amount") { resolve(terms(regularBilling = regular(amount = amount)), currency) }
            assertEquals("Apple Pay recurring: regularBilling.amount has more decimals than the currency allows", e.message)
        }
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "9.999")), hidden = "9.999")
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1200.5")), "JPY")
        assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = "1.23456")), "UYW")
        assertMessage("regularBilling.amount is too large", terms(regularBilling = regular(amount = "92233720368547758.08")))
        listOf("", "-1.00", "+1.00", "1e2", "1,00", "1.", ".50", "1.2.3", " 1.00", "١.٠٠").forEach {
            assertRejected("regularBilling.amount", terms(regularBilling = regular(amount = it)))
        }
        assertRejected("trialBilling.amount", trialTerms(trial(amount = "0.5"), regular(amount = "1200")), "JPY")
    }

    // The order amount keeps its own decimals; it matches when it is the same amount.
    @Test
    fun orderAmount_isComparedLosslessly() {
        assertTrue(orderAmountMatches("9.99", ResolvedAmount(999, 2)))
        assertTrue(orderAmountMatches("1200.00", ResolvedAmount(1200, 0)))
        assertTrue(orderAmountMatches("12.35", ResolvedAmount(12350, 3)))
        assertTrue(orderAmountMatches("0.00", ResolvedAmount(0, 2)))
        assertTrue(orderAmountMatches("12", ResolvedAmount(1200, 2)))
        assertTrue(orderAmountMatches("01.00", ResolvedAmount(100, 2)))
        assertFalse(orderAmountMatches("19.99", ResolvedAmount(2000, 2)))
        assertFalse(orderAmountMatches("12.34", ResolvedAmount(12345, 3)))
        assertFalse(orderAmountMatches("1200.50", ResolvedAmount(1200, 0)))
        listOf("", "-1.00", "1e3", "1,00", "1.").forEach { assertFalse(orderAmountMatches(it, ResolvedAmount(100, 2)), it) }
    }

    // --- Texts -----------------------------------------------------------------------------------

    // Texts are the merchant's own: only blank text and the agreement's length limit are refused.
    @Test
    fun badTexts_onlyBlankOrAgreementTooLong_areRejected() {
        assertMessage("paymentDescription is required", terms(paymentDescription = "  "))
        assertMessage("regularBilling.label is required", terms(regularBilling = regular(label = " \t\n")))
        assertMessage("billingAgreement is required", terms(billingAgreement = "   "))
        resolve(terms(paymentDescription = "a".repeat(5000), regularBilling = regular(label = "a".repeat(5000))))
        resolve(trialTerms(trialBilling = trial(label = "a".repeat(5000))))
    }

    @Test
    fun acceptedTextBounds() {
        val resolved = resolve(
            terms(
                paymentDescription = "Abonnement Demo HiPay",
                regularBilling = regular(label = "Abonnement \uD83C\uDF81"),
                billingAgreement = "Line one\nLine two\r\n" + "a".repeat(481),
            ),
        )
        assertEquals(500, resolved.billingAgreement!!.length)
        assertEquals("Abonnement \uD83C\uDF81", resolved.regular.label)
        resolve(terms(paymentDescription = "اشتراك شهري"))
    }

    // The agreement is optional: absent or empty, it is absent.
    @Test
    fun agreement_absentOrEmpty_isAbsent() {
        assertNull(resolve(terms(billingAgreement = null)).billingAgreement)
        assertNull(resolve(terms(billingAgreement = "")).billingAgreement)
    }

    // No character restriction: emoji, right-to-left and accented text, line breaks, all pass as given.
    @Test
    fun anyText_isAcceptedAsGiven() {
        listOf(
            "Famille \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 \uD83C\uDDEB\uD83C\uDDF7",
            "اشتراك شهري",
            "Abonnement privilège",
            "Premium\nmensuel",
            "日本語プラン",
        ).forEach { label ->
            assertEquals(label, resolve(terms(regularBilling = regular(label = label))).regular.label)
        }
    }

    // --- URLs ------------------------------------------------------------------------------------

    // Jira: https and a host. The rest of the URL is left to the platform parser.
    @Test
    fun badUrls_areRejectedNamingTheField() {
        listOf(
            "http://shop.example/account",
            "ftp://shop.example",
            "https://",
            "https:///account",
            "https://user@/account",
            "https://:8443/",
            "shop.example/account",
            "pas une url",
        ).forEach { assertRejected("managementURL", terms(managementURL = it), hidden = it.takeIf { v -> v.length > 6 }) }
        assertRejected("tokenNotificationURL", terms(tokenNotificationURL = "ftp://shop.example"), hidden = "ftp")
    }

    @Test
    fun acceptedUrls() {
        listOf(
            "HTTPS://Shop.fr",
            "https://a:8443/p?q=1#f",
            "https://shop.example:8443/account?id=1&lang=fr#top",
            "https://xn--boutique--9ra.fr/account",
            "https://user:pass@shop.example/account",
            "https://[::1]/",
            "https://shop.example/" + "a".repeat(5000),
        ).forEach { resolve(terms(managementURL = it)) }
    }

    // --- Check order -----------------------------------------------------------------------------

    // Several faults at once: the first in declaration order is reported, the end date last.
    @Test
    fun checksRunInDeclarationOrder() {
        fun broken(
            paymentDescription: String = "",
            regularBilling: RecurringBilling = regular(label = "", amount = "0", intervalCount = 0, startDate = today, endDate = today),
            trialBilling: TrialBilling? = trial(label = "", amount = "x", intervalCount = 0),
            managementURL: String = "x",
            tokenNotificationURL: String = "x",
            billingAgreement: String? = "a".repeat(501),
        ) = RecurringTerms(RecurringPlan.TRIAL, paymentDescription, regularBilling, trialBilling, managementURL, tokenNotificationURL, billingAgreement)

        assertRejected("paymentDescription", broken())
        assertRejected("regularBilling.label", broken(paymentDescription = "Plan"))
        assertRejected("regularBilling.amount", broken("Plan", regular(amount = "0", intervalCount = 0, startDate = today, endDate = today)))
        assertRejected("regularBilling.intervalCount", broken("Plan", regular(intervalCount = 0, startDate = today, endDate = today)))
        assertRejected("regularBilling.startDate", broken("Plan", regular(startDate = today, endDate = today)))
        val regularOk = regular(endDate = today)
        assertRejected("trialBilling.label", broken("Plan", regularOk))
        assertRejected("trialBilling.amount", broken("Plan", regularOk, trial(amount = "x", intervalCount = 0)))
        assertRejected("trialBilling.intervalCount", broken("Plan", regularOk, trial(intervalCount = 0)))
        assertRejected("regularBilling.endDate", broken("Plan", regularOk, trial()))
        assertRejected("managementURL", broken("Plan", regular(), trial()))
        assertRejected("tokenNotificationURL", broken("Plan", regular(), trial(), "https://shop.example"))
        assertRejected("billingAgreement", broken("Plan", regular(), trial(), "https://shop.example", "https://shop.example"))
    }

    // The schedule the mandate returns: the same days the sheet shows.
    @Test
    fun theScheduleFollowsThePlan() {
        val trial = resolve(trialTerms())
        assertEquals("2026-11-20", trial.regularStartDate.isoString())
        assertEquals("2026-10-20", trial.trial?.startDate?.isoString())
        assertEquals("2026-11-20", trial.trial?.endDate?.isoString())

        val deferred = resolve(terms(plan = RecurringPlan.DEFERRED, regularBilling = regular(startDate = "2026-11-15")))
        assertEquals("2026-11-15", deferred.regularStartDate.isoString())
        assertNull(deferred.trial)

        assertEquals("2026-10-20", resolve(terms()).regularStartDate.isoString())

        val monthEnd = resolve(trialTerms(), on = "2027-01-31")
        assertEquals("2027-02-28", monthEnd.regularStartDate.isoString())
        assertEquals("2027-02-28", monthEnd.trial?.endDate?.isoString())
    }
}
