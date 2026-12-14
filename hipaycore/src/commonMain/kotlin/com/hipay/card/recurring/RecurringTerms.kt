// PCI: com.hipay.card path — never log here.
package com.hipay.card.recurring

import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException

/**
 * The subscription terms the Apple Pay sheet shows, as the merchant describes them. The SDK checks
 * them against the [plan] before the sheet opens and computes only what follows from them: the trial
 * end (the regular start date) and the total due today.
 *
 * Amounts are decimal strings with at most the currency's ISO 4217 decimals ("20.00" or "20" in EUR,
 * "1200" in JPY, "12.345" in TND). Dates are `YYYY-MM-DD` strings, Gregorian calendar days in the
 * customer's time zone. URLs are `https` strings.
 *
 * @property plan which of [regularBilling] start and end dates and [trialBilling] are expected.
 * @property tokenNotificationURL where Apple notifies the merchant of changes to the token; mandatory.
 * @property billingAgreement optional; empty means absent.
 */
public class RecurringTerms(
    public val plan: RecurringPlan,
    public val paymentDescription: String,
    public val regularBilling: RecurringBilling,
    public val trialBilling: TrialBilling?,
    public val managementURL: String,
    public val tokenNotificationURL: String,
    public val billingAgreement: String? = null,
)

/**
 * The plan types, a HiPay notion never sent to the wallet. Expected inputs and total due today:
 * - [SIMPLE]: no start, no end, no trial; total = the regular amount.
 * - [DEFERRED]: a start after today, no end, no trial; total = 0.
 * - [BOUNDED]: an end, an optional start after today, no trial; total = the regular amount, 0 with a start.
 * - [TRIAL]: a trial, no start (the SDK computes it), an optional end; total = the trial amount.
 */
public enum class RecurringPlan { SIMPLE, TRIAL, DEFERRED, BOUNDED }

/**
 * The recurring instalment, [amount] per [intervalCount] [interval]s, dates as `YYYY-MM-DD` when the
 * plan takes them. [startDate] is the first payment; [endDate] is the end of the subscription,
 * excluded: the last payment falls one interval before it. Twelve monthly payments from 2026-12-17
 * end on 2027-12-17 (last payment 2027-11-17), and the Apple Pay sheet reads 12 months.
 */
public class RecurringBilling(
    public val label: String,
    public val amount: String,
    public val interval: RecurringInterval,
    public val intervalCount: Int,
    public val startDate: String? = null,
    public val endDate: String? = null,
)

/**
 * A trial from today for [intervalCount] [interval]s, free ("0") or paid; [amount] covers the whole
 * trial, once. The regular billing starts when it ends.
 */
public class TrialBilling(
    public val label: String,
    public val amount: String,
    public val interval: RecurringInterval,
    public val intervalCount: Int,
)

/** The billing interval unit. */
public enum class RecurringInterval { DAY, WEEK, MONTH, YEAR }

/** A Gregorian calendar day, without time or time zone. */
internal class HiPayDate(
    val year: Int,
    val month: Int,
    val day: Int,
)

/** The calendar units wallets know: PassKit has no week, so a week is sent as seven days. */
internal enum class RecurringUnit { DAY, MONTH, YEAR }

/** An amount in integer minor units, with its currency's ISO 4217 exponent. */
internal class ResolvedAmount(val minorUnits: Long, val exponent: Int)

/** A checked billing line, its interval already in [RecurringUnit]. */
internal class ResolvedBilling(
    val label: String,
    val amount: ResolvedAmount,
    val unit: RecurringUnit,
    val count: Int,
    val startDate: HiPayDate?,
    val endDate: HiPayDate?,
)

/**
 * The checked terms, in the shape a wallet builder only has to translate. [currency] is uppercased;
 * [trial] runs from [today] to the regular start date, both set.
 */
internal class ResolvedRecurringTerms(
    val today: HiPayDate,
    val plan: RecurringPlan,
    val currency: String,
    val paymentDescription: String,
    val trial: ResolvedBilling?,
    val regular: ResolvedBilling,
    val total: ResolvedAmount,
    val managementURL: String,
    val tokenNotificationURL: String,
    val billingAgreement: String?,
)

/**
 * Checks [terms] against [currency] and [referenceDate] (today's date as the merchant backend states
 * it, never the device clock), so the sheet can never open on a value the wallet rejects or a term the
 * plan does not allow. Checks run in declaration order, except the regular end date, checked once the
 * trial has fixed the start; the reported parameter is therefore deterministic. Messages name the
 * parameter, never its value.
 */
@Throws(HiPayException::class)
internal fun resolveRecurringTerms(
    terms: RecurringTerms,
    currency: String,
    referenceDate: String,
): ResolvedRecurringTerms {
    val today = requireDate(referenceDate, "referenceDate")
    val plan = terms.plan
    val exponent = minorUnitExponent(currency)
    requireText(terms.paymentDescription, "paymentDescription")

    val regular = terms.regularBilling
    requireText(regular.label, "regularBilling.label")
    val regularAmount = requireAmount(regular.amount, "regularBilling.amount", exponent)
    if (regularAmount.minorUnits == 0L) fail("regularBilling.amount", "must be greater than zero")
    requireIntervalCount(regular.intervalCount, "regularBilling.intervalCount")
    requireExpected(regular.startDate, "regularBilling.startDate", plan == RecurringPlan.DEFERRED, plan.allowsStartDate)
    val regularStart = regular.startDate?.let {
        val start = requireDate(it, "regularBilling.startDate")
        if (start <= today) fail("regularBilling.startDate", "must be after today")
        start
    }
    requireExpected(regular.endDate, "regularBilling.endDate", plan == RecurringPlan.BOUNDED, plan.allowsEndDate)

    requireExpected(terms.trialBilling, "trialBilling", plan == RecurringPlan.TRIAL, plan == RecurringPlan.TRIAL)
    val trial = terms.trialBilling?.let { trial ->
        requireText(trial.label, "trialBilling.label")
        val amount = requireAmount(trial.amount, "trialBilling.amount", exponent)
        requireIntervalCount(trial.intervalCount, "trialBilling.intervalCount")
        val end = today.plus(trial.interval, trial.intervalCount) ?: fail("trialBilling.intervalCount", "is too large")
        val (unit, count) = trial.interval.toUnit(trial.intervalCount)
        ResolvedBilling(trial.label, amount, unit, count, today, end)
    }

    // The trial fixes the regular start; the end comes at least one interval after it: one payment at least.
    val startDate = trial?.endDate ?: regularStart
    val regularEnd = regular.endDate?.let {
        val earliest = (startDate ?: today).plus(regular.interval, regular.intervalCount)
        val reference = if (startDate == null) "today" else "regularBilling.startDate"
        val end = requireDate(it, "regularBilling.endDate")
        // No representable earliest date means no end date can be one interval after the start.
        if (earliest == null || end < earliest) {
            fail("regularBilling.endDate", "must be at least one interval after $reference")
        }
        end
    }

    requireHttpsUrl(terms.managementURL, "managementURL")
    requireHttpsUrl(terms.tokenNotificationURL, "tokenNotificationURL")
    val billingAgreement = terms.billingAgreement?.takeIf { it.isNotEmpty() }
    billingAgreement?.let { requireText(it, "billingAgreement", MAX_AGREEMENT_LENGTH) }

    // Due today, from the plan alone: the first instalment unless it starts later, or the trial.
    val total = when {
        trial != null -> trial.amount.minorUnits
        startDate == null -> regularAmount.minorUnits
        else -> 0L
    }
    val (unit, count) = regular.interval.toUnit(regular.intervalCount)
    return ResolvedRecurringTerms(
        today = today,
        plan = plan,
        currency = currency.uppercase(),
        paymentDescription = terms.paymentDescription,
        trial = trial,
        regular = ResolvedBilling(regular.label, regularAmount, unit, count, startDate, regularEnd),
        total = ResolvedAmount(total, exponent),
        managementURL = terms.managementURL,
        tokenNotificationURL = terms.tokenNotificationURL,
        billingAgreement = billingAgreement,
    )
}

/** The first regular instalment: the trial end, the merchant's later start, or today. */
internal val ResolvedRecurringTerms.regularStartDate: HiPayDate get() = regular.startDate ?: today

/** The day as `yyyy-MM-dd`, the format the terms take. */
internal fun HiPayDate.isoString(): String =
    "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

private val RecurringPlan.allowsStartDate: Boolean
    get() = this == RecurringPlan.DEFERRED || this == RecurringPlan.BOUNDED

private val RecurringPlan.allowsEndDate: Boolean
    get() = this == RecurringPlan.BOUNDED || this == RecurringPlan.TRIAL

// Required implies allowed; a value outside the plan is named rather than silently ignored.
private fun requireExpected(value: Any?, parameter: String, required: Boolean, allowed: Boolean) {
    if (value == null && required) fail(parameter, "is required for this plan")
    if (value != null && !allowed) fail(parameter, "is not expected for this plan")
}

private fun requireIntervalCount(count: Int, parameter: String) {
    if (count < 1) fail(parameter, "must be at least 1")
    // Technical guard only: a week is sent as count × 7 days, which must still fit an Int.
    if (count > MAX_INTERVAL_COUNT) fail(parameter, "is too large")
}

private fun RecurringInterval.toUnit(count: Int): Pair<RecurringUnit, Int> = when (this) {
    RecurringInterval.DAY -> RecurringUnit.DAY to count
    RecurringInterval.WEEK -> RecurringUnit.DAY to count * DAYS_PER_WEEK
    RecurringInterval.MONTH -> RecurringUnit.MONTH to count
    RecurringInterval.YEAR -> RecurringUnit.YEAR to count
}

/**
 * Whether the order [amount] is exactly [total]. Unlike the terms' amounts, trailing zero decimals are
 * tolerated here, for the order amount only: the order keeps its own 2-decimal format, so "1200.00"
 * matches a JPY total of 1200.
 */
internal fun orderAmountMatches(amount: String, total: ResolvedAmount): Boolean {
    val decimal = parseDecimal(amount) ?: return false
    return Decimal(decimal.integer, decimal.fraction.trimEnd('0')).toMinorUnits(total.exponent) == total.minorUnits
}

/** The ISO 4217 minor unit of [currency]: 2 unless the currency is a known exception. */
internal fun minorUnitExponent(currency: String): Int = when (currency.uppercase()) {
    in ZERO_DECIMAL_CURRENCIES -> 0
    in THREE_DECIMAL_CURRENCIES -> 3
    in FOUR_DECIMAL_CURRENCIES -> 4
    else -> 2
}

private val ZERO_DECIMAL_CURRENCIES = setOf(
    "BIF", "CLP", "DJF", "GNF", "ISK", "JPY", "KMF", "KRW", "PYG", "RWF", "UGX", "UYI", "VND", "VUV",
    "XAF", "XOF", "XPF",
)
private val THREE_DECIMAL_CURRENCIES = setOf("BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND")
private val FOUR_DECIMAL_CURRENCIES = setOf("CLF", "UYW")

private const val MAX_AGREEMENT_LENGTH = 500
private const val ISO_DATE_LENGTH = 10
private const val DAYS_PER_WEEK = 7
private const val MAX_INTERVAL_COUNT = Int.MAX_VALUE / DAYS_PER_WEEK

private fun fail(parameter: String, reason: String): Nothing = throw HiPayException(
    code = HiPayErrorCode.VALIDATION,
    message = "Apple Pay recurring: $parameter $reason",
)

/**
 * Parses a non-negative amount to integer minor units, never through floating point. At most the
 * currency's decimals ("12.50", "12.5" or "12" in EUR; "1200" in JPY), fewer padded with zeros; more
 * are refused, even zeros, so nothing is ever rounded.
 */
private fun requireAmount(value: String, parameter: String, exponent: Int): ResolvedAmount {
    val decimal = parseDecimal(value) ?: fail(parameter, "must be a decimal amount")
    if (decimal.fraction.length > exponent) fail(parameter, "has more decimals than the currency allows")
    // Technical guard only: the minor units must fit a Long.
    val minorUnits = decimal.toMinorUnits(exponent) ?: fail(parameter, "is too large")
    return ResolvedAmount(minorUnits, exponent)
}

/** An unsigned decimal split at '.', leading integer zeros dropped. */
private class Decimal(val integer: String, val fraction: String)

// ASCII digits, '.' as the only separator, no sign or exponent.
private fun parseDecimal(value: String): Decimal? {
    val integer = value.substringBefore('.')
    val fraction = value.substringAfter('.', missingDelimiterValue = "")
    val wellFormed = integer.isNotEmpty() && integer.all { it in '0'..'9' } &&
        fraction.all { it in '0'..'9' } && (fraction.isNotEmpty() || '.' !in value)
    return if (wellFormed) Decimal(integer.trimStart('0'), fraction) else null
}

// Null when the amount needs more decimals than [exponent] (it would have to be rounded) or when its
// minor units overflow a Long.
private fun Decimal.toMinorUnits(exponent: Int): Long? =
    if (fraction.length > exponent) null else (integer + fraction.padEnd(exponent, '0')).ifEmpty { "0" }.toLongOrNull()

// Non-blank text, within [maxLength] UTF-16 units when given; its characters are the merchant's own.
private fun requireText(value: String, parameter: String, maxLength: Int? = null) {
    if (value.isBlank()) fail(parameter, "is required")
    if (maxLength != null && value.length > maxLength) fail(parameter, "must be at most $maxLength characters")
}

// `YYYY-MM-DD` with ASCII digits, then a day that exists in the Gregorian calendar.
private fun requireDate(value: String, parameter: String): HiPayDate {
    val wellFormed = value.length == ISO_DATE_LENGTH && value[4] == '-' && value[7] == '-' &&
        value.withIndex().all { (i, c) -> i == 4 || i == 7 || c in '0'..'9' }
    if (!wellFormed) fail(parameter, "must be a YYYY-MM-DD date")
    val date = HiPayDate(value.substring(0, 4).toInt(), value.substring(5, 7).toInt(), value.substring(8, 10).toInt())
    if (!date.isValid()) fail(parameter, "must be a valid calendar date")
    return date
}

/** The amount in its currency's decimals, as the sheet shows it: "0.00" and "9.99" in EUR, "1200" in JPY. */
internal fun ResolvedAmount.toDecimalString(): String {
    val digits = minorUnits.toString().padStart(exponent + 1, '0')
    return if (exponent == 0) digits else digits.dropLast(exponent) + "." + digits.takeLast(exponent)
}

internal fun HiPayDate.isValid(): Boolean = month in 1..12 && day in 1..daysInMonth(year, month)

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
    4, 6, 9, 11 -> 30
    else -> 31
}

private operator fun HiPayDate.compareTo(other: HiPayDate): Int =
    compareValuesBy(this, other, { it.year }, { it.month }, { it.day })

/**
 * Calendar arithmetic on a valid date: days and weeks are exact; months and years keep the day of the
 * month, clamped to the last day of the target month (31 January + 1 month = 28 or 29 February),
 * as the iOS calendar does. Null when the resulting year does not fit an Int (a technical guard).
 */
internal fun HiPayDate.plus(interval: RecurringInterval, count: Int): HiPayDate? = when (interval) {
    RecurringInterval.DAY -> fromEpochDay(toEpochDay() + count)
    RecurringInterval.WEEK -> fromEpochDay(toEpochDay() + count.toLong() * DAYS_PER_WEEK)
    RecurringInterval.MONTH -> plusMonths(count.toLong())
    RecurringInterval.YEAR -> plusMonths(count.toLong() * 12)
}

private fun HiPayDate.plusMonths(months: Long): HiPayDate? {
    val total = year * 12L + (month - 1) + months
    val newYear = total.floorDiv(12L).toIntOrNull() ?: return null
    val newMonth = total.mod(12L).toInt() + 1
    return HiPayDate(newYear, newMonth, minOf(day, daysInMonth(newYear, newMonth)))
}

private fun Long.toIntOrNull(): Int? = if (this in Int.MIN_VALUE..Int.MAX_VALUE) toInt() else null

// Days since 1970-01-01 in the proleptic Gregorian calendar (H. Hinnant's civil-date algorithm).
private fun HiPayDate.toEpochDay(): Long {
    val y = (if (month <= 2) year - 1 else year).toLong()
    val era = y.floorDiv(400L)
    val yearOfEra = y - era * 400
    val dayOfYear = (153 * ((month + 9) % 12) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146097 + dayOfEra - 719468
}

private fun fromEpochDay(epochDay: Long): HiPayDate? {
    val z = epochDay + 719468
    val era = z.floorDiv(146097L)
    val dayOfEra = z - era * 146097
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val mp = (5 * dayOfYear + 2) / 153
    val day = (dayOfYear - (153 * mp + 2) / 5 + 1).toInt()
    val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
    val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toIntOrNull() ?: return null
    return HiPayDate(year, month, day)
}

/** An `https` URL (scheme case-insensitive) with a non-empty host. */
private fun requireHttpsUrl(value: String, parameter: String) {
    if (value.isEmpty()) fail(parameter, "is required")
    if (!value.startsWith(HTTPS_PREFIX, ignoreCase = true)) fail(parameter, "must be an https URL with a host")
    val authority = value.substring(HTTPS_PREFIX.length).takeWhile { it != '/' && it != '?' && it != '#' }
    val host = authority.substringAfterLast('@').substringBefore(':')
    if (host.isBlank()) fail(parameter, "must be an https URL with a host")
}

private const val HTTPS_PREFIX = "https://"
