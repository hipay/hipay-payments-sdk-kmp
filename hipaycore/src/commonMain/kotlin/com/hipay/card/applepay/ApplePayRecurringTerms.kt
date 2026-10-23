// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException

/**
 * The subscription terms the Apple Pay sheet shows, as the merchant describes them. The SDK checks
 * their consistency ([resolveRecurringTerms]) and never computes a date or an amount on its own.
 *
 * Amounts are decimal strings exactly representable in the currency's ISO 4217 minor unit ("20.00" or
 * "20" in EUR, "1200" in JPY, "12.345" in TND); extra decimals must be zeros. Dates are Gregorian
 * calendar days, in the customer's time zone.
 *
 * @property oneOffLines what is paid today besides the subscription itself (goods, set-up fee,
 *   prorata), each strictly positive.
 * @property total the amount due today. Optional: it follows from the lines, and when given it must
 *   match them, which catches a forgotten line before the sheet shows a wrong total. A trial counts
 *   for its first interval only.
 * @property billingAgreement the only text that may contain line breaks; empty means absent.
 */
internal class ApplePayRecurringTerms(
    val paymentDescription: String,
    val regularBilling: ApplePayRegularBilling,
    val trialBilling: ApplePayTrialBilling?,
    val oneOffLines: List<ApplePayOneOffLine>,
    val total: String?,
    val managementURL: String,
    val tokenNotificationURL: String,
    val billingAgreement: String?,
)

/**
 * The recurring instalment. Without [startDate] the first instalment is due today; with it, today's
 * total no longer includes it. [endDate] is the last instalment.
 */
internal class ApplePayRegularBilling(
    val label: String,
    val amount: String,
    val interval: ApplePayRecurringInterval,
    val intervalCount: Int,
    val startDate: HiPayDate?,
    val endDate: HiPayDate?,
)

/**
 * A trial running from today to the regular start date, free ("0.00") or paid. [amount] is charged per
 * interval, the regular one, as Apple shows it; only the first interval is due today.
 */
internal class ApplePayTrialBilling(
    val label: String,
    val amount: String,
)

internal class ApplePayOneOffLine(
    val label: String,
    val amount: String,
)

internal enum class ApplePayRecurringInterval { DAY, WEEK, MONTH, YEAR }

/** A Gregorian calendar day, without time or time zone. */
internal class HiPayDate(
    val year: Int,
    val month: Int,
    val day: Int,
)

/** The calendar units PassKit knows: it has no week, so a week is sent as seven days. */
internal enum class ApplePayRecurringUnit { DAY, MONTH, YEAR }

/** An amount in integer minor units, with its currency's ISO 4217 exponent. */
internal class ResolvedAmount(val minorUnits: Long, val exponent: Int)

internal class ResolvedLine(val label: String, val amount: ResolvedAmount)

internal class ResolvedRegularBilling(
    val label: String,
    val amount: ResolvedAmount,
    val unit: ApplePayRecurringUnit,
    val count: Int,
    val startDate: HiPayDate?,
    val endDate: HiPayDate?,
)

/** The trial reuses the regular interval; it runs from [startDate] (today) to [endDate] (regular start). */
internal class ResolvedTrialBilling(
    val label: String,
    val amount: ResolvedAmount,
    val startDate: HiPayDate,
    val endDate: HiPayDate,
)

/** The checked terms, in the shape the iOS builder only has to translate. [currency] is uppercased. */
internal class ResolvedRecurringTerms(
    val currency: String,
    val paymentDescription: String,
    val oneOffLines: List<ResolvedLine>,
    val trial: ResolvedTrialBilling?,
    val regular: ResolvedRegularBilling,
    val total: ResolvedAmount,
    val managementURL: String,
    val tokenNotificationURL: String,
    val billingAgreement: String?,
)

/**
 * Checks [terms] against [currency] and [today] (the customer's local date), in declaration order so
 * the reported parameter is deterministic. Every value PassKit receives is checked here first: PassKit
 * answers a bad one with an Objective-C exception Kotlin cannot catch, or silently refuses the sheet.
 * Messages name the parameter, never its value.
 */
@Throws(HiPayException::class)
internal fun resolveRecurringTerms(
    terms: ApplePayRecurringTerms,
    currency: String,
    today: HiPayDate,
): ResolvedRecurringTerms {
    val exponent = minorUnitExponent(currency)
    // 29 February has no counterpart in a common year: the horizon falls back to the 28th.
    val horizonYear = today.year + MAX_YEARS_AHEAD
    val horizon = HiPayDate(horizonYear, today.month, minOf(today.day, daysInMonth(horizonYear, today.month)))
    requireText(terms.paymentDescription, "paymentDescription", MAX_LABEL_LENGTH)

    val regular = terms.regularBilling
    requireText(regular.label, "regularBilling.label", MAX_LABEL_LENGTH)
    val regularAmount = requireAmount(regular.amount, "regularBilling.amount", exponent)
    if (regularAmount.minorUnits == 0L) fail("regularBilling.amount", "must be greater than zero")
    if (regular.intervalCount !in 1..MAX_INTERVAL_COUNT) {
        fail("regularBilling.intervalCount", "must be between 1 and $MAX_INTERVAL_COUNT")
    }
    regular.startDate?.let { requireDate(it, "regularBilling.startDate", today, "today", horizon) }
    regular.endDate?.let {
        if (regular.startDate != null) {
            requireDate(it, "regularBilling.endDate", regular.startDate, "regularBilling.startDate", horizon)
        } else {
            requireDate(it, "regularBilling.endDate", today, "today", horizon)
        }
    }

    val trial = terms.trialBilling?.let { trial ->
        requireText(trial.label, "trialBilling.label", MAX_LABEL_LENGTH)
        val amount = requireAmount(trial.amount, "trialBilling.amount", exponent)
        val start = regular.startDate ?: fail("trialBilling", "requires regularBilling.startDate")
        ResolvedTrialBilling(trial.label, amount, today, start)
    }

    if (terms.oneOffLines.size > MAX_ONE_OFF_LINES) fail("oneOffLines", "must have at most $MAX_ONE_OFF_LINES lines")
    val lines = terms.oneOffLines.mapIndexed { index, line ->
        requireText(line.label, "oneOffLines[$index].label", MAX_LABEL_LENGTH)
        val amount = requireAmount(line.amount, "oneOffLines[$index].amount", exponent)
        if (amount.minorUnits == 0L) fail("oneOffLines[$index].amount", "must be greater than zero")
        ResolvedLine(line.label, amount)
    }

    // Due today: the one-off lines, the first instalment unless it starts later, and the first trial
    // interval.
    val expected = lines.sumOf { it.amount.minorUnits } +
        (if (regular.startDate == null) regularAmount.minorUnits else 0L) +
        (trial?.amount?.minorUnits ?: 0L)
    terms.total?.let {
        val given = requireAmount(it, "total", exponent)
        if (given.minorUnits != expected) fail("total", "must equal the amount due today from the lines")
    }

    requireHttpsUrl(terms.managementURL, "managementURL")
    requireHttpsUrl(terms.tokenNotificationURL, "tokenNotificationURL")
    val billingAgreement = terms.billingAgreement?.takeIf { it.isNotEmpty() }
    billingAgreement?.let { requireText(it, "billingAgreement", MAX_AGREEMENT_LENGTH, lineBreaksAllowed = true) }

    val (unit, count) = when (regular.interval) {
        ApplePayRecurringInterval.DAY -> ApplePayRecurringUnit.DAY to regular.intervalCount
        ApplePayRecurringInterval.WEEK -> ApplePayRecurringUnit.DAY to regular.intervalCount * 7
        ApplePayRecurringInterval.MONTH -> ApplePayRecurringUnit.MONTH to regular.intervalCount
        ApplePayRecurringInterval.YEAR -> ApplePayRecurringUnit.YEAR to regular.intervalCount
    }
    return ResolvedRecurringTerms(
        currency = currency.uppercase(),
        paymentDescription = terms.paymentDescription,
        oneOffLines = lines,
        trial = trial,
        regular = ResolvedRegularBilling(
            regular.label, regularAmount, unit, count, regular.startDate, regular.endDate,
        ),
        total = ResolvedAmount(expected, exponent),
        managementURL = terms.managementURL,
        tokenNotificationURL = terms.tokenNotificationURL,
        billingAgreement = billingAgreement,
    )
}

/**
 * Whether the order [amount] is exactly [total], read with the same lossless rule as the terms: the
 * order keeps its own 2-decimal format, so "1200.00" matches a JPY total of 1200.
 */
internal fun orderAmountMatches(amount: String, total: ResolvedAmount): Boolean =
    parseDecimal(amount)?.toMinorUnits(total.exponent) == total.minorUnits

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

private const val MAX_LABEL_LENGTH = 200
private const val MAX_AGREEMENT_LENGTH = 500
private const val MAX_INTEGER_DIGITS = 9
private const val MAX_INTERVAL_COUNT = 999
private const val MAX_ONE_OFF_LINES = 10
private const val MAX_YEARS_AHEAD = 100
private const val MAX_URL_LENGTH = 2048

private fun fail(parameter: String, reason: String): Nothing = throw HiPayException(
    code = HiPayErrorCode.VALIDATION,
    message = "Apple Pay recurring: $parameter $reason",
)

/**
 * Parses a non-negative amount to integer minor units, never through floating point. Extra decimals
 * are accepted only when they are zeros ("12.50" or "12.5" in EUR, "1200.00" in JPY): the amount must
 * be exactly representable, so nothing is ever rounded.
 */
private fun requireAmount(value: String, parameter: String, exponent: Int): ResolvedAmount {
    val decimal = parseDecimal(value)
        ?: fail(parameter, "must be a decimal amount with at most $MAX_INTEGER_DIGITS integer digits")
    val minorUnits = decimal.toMinorUnits(exponent)
        ?: fail(parameter, "has more decimals than the currency allows")
    return ResolvedAmount(minorUnits, exponent)
}

/** An unsigned decimal split at '.', trailing fraction zeros dropped. */
private class Decimal(val integer: String, val fraction: String)

// ASCII digits, '.' as the only separator, no leading zero, no sign or exponent.
private fun parseDecimal(value: String): Decimal? {
    val integer = value.substringBefore('.')
    val fraction = value.substringAfter('.', missingDelimiterValue = "")
    val wellFormed = integer.isNotEmpty() && integer.length <= MAX_INTEGER_DIGITS &&
        integer.all { it in '0'..'9' } && (integer == "0" || integer.first() != '0') &&
        fraction.all { it in '0'..'9' } && (fraction.isNotEmpty() || '.' !in value)
    return if (wellFormed) Decimal(integer, fraction.trimEnd('0')) else null
}

// Null when the amount needs more decimals than [exponent]: it would have to be rounded.
private fun Decimal.toMinorUnits(exponent: Int): Long? =
    if (fraction.length > exponent) null else (integer + fraction.padEnd(exponent, '0')).toLong()

/**
 * Visible text within [maxLength] UTF-16 units. Any script and emoji are accepted; refused are the
 * control characters, the bidirectional controls (they reorder what the customer reads), the Unicode
 * line/paragraph separators and unpaired surrogates. Text made only of whitespace and format
 * characters (zero-width) counts as blank. Line breaks only where [lineBreaksAllowed].
 */
private fun requireText(value: String, parameter: String, maxLength: Int, lineBreaksAllowed: Boolean = false) {
    if (value.all { it.isWhitespace() || it.category == CharCategory.FORMAT }) fail(parameter, "is required")
    if (value.length > maxLength) fail(parameter, "must be at most $maxLength characters")
    val displayable = value.indices.all { index ->
        val char = value[index]
        (lineBreaksAllowed && (char == '\n' || char == '\r')) ||
            (!char.isForbiddenInText() && !value.isUnpairedSurrogateAt(index))
    }
    if (!displayable) fail(parameter, "contains a character that cannot be displayed")
}

private fun Char.isForbiddenInText(): Boolean =
    category == CharCategory.CONTROL ||
        this == '\u061C' || this == '\u200E' || this == '\u200F' ||
        this in '\u202A'..'\u202E' ||
        this in '\u2066'..'\u2069' ||
        this == '\u2028' || this == '\u2029'

private fun String.isUnpairedSurrogateAt(index: Int): Boolean {
    val char = this[index]
    return when {
        char.isHighSurrogate() -> getOrNull(index + 1)?.isLowSurrogate() != true
        char.isLowSurrogate() -> getOrNull(index - 1)?.isHighSurrogate() != true
        else -> false
    }
}

private fun requireDate(
    date: HiPayDate,
    parameter: String,
    after: HiPayDate,
    afterName: String,
    horizon: HiPayDate,
) {
    if (!date.isValid()) fail(parameter, "must be a valid calendar date")
    if (date.compareTo(after) <= 0) fail(parameter, "must be after $afterName")
    if (date.compareTo(horizon) > 0) fail(parameter, "must be within $MAX_YEARS_AHEAD years")
}

internal fun HiPayDate.isValid(): Boolean = month in 1..12 && day in 1..daysInMonth(year, month)

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
    4, 6, 9, 11 -> 30
    else -> 31
}

private fun HiPayDate.compareTo(other: HiPayDate): Int =
    compareValuesBy(this, other, { it.year }, { it.month }, { it.day })

/**
 * A plain https URL: ASCII, RFC 3986 characters without brackets, a host of dot-separated labels, no
 * user info, a port in 1..65535 if any, at most one fragment. Only shapes every parser reads alike,
 * `NSURL` included, so the check holds identically on every channel.
 */
private fun requireHttpsUrl(value: String, parameter: String) {
    if (value.isEmpty()) fail(parameter, "is required")
    if (!isStrictHttpsUrl(value)) {
        fail(parameter, "must be an https URL with a host, no user info, at most $MAX_URL_LENGTH characters")
    }
}

private fun isStrictHttpsUrl(value: String): Boolean {
    if (value.length > MAX_URL_LENGTH || !value.all { it in URL_CHARACTERS }) return false
    if (!value.startsWith(HTTPS_PREFIX, ignoreCase = true)) return false
    if (value.count { it == '#' } > 1 || !hasValidPercentEncoding(value)) return false
    val authority = value.substring(HTTPS_PREFIX.length).takeWhile { it != '/' && it != '?' && it != '#' }
    if ('@' in authority) return false
    val host = authority.substringBefore(':')
    val port = if (':' in authority) authority.substringAfter(':') else null
    val validHost = host.split('.').all { label ->
        label.isNotEmpty() && label.first() != '-' && label.last() != '-' &&
            label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
    }
    if (!validHost) return false
    return port == null || (port.length in 1..5 && port.all { it in '0'..'9' } && port.toInt() in 1..65535)
}

private const val HTTPS_PREFIX = "https://"

private val URL_CHARACTERS: Set<Char> =
    (('a'..'z') + ('A'..'Z') + ('0'..'9') + "-._~:/?#@!$&'()*+,;=%".toList()).toSet()

private fun hasValidPercentEncoding(value: String): Boolean {
    var index = value.indexOf('%')
    while (index >= 0) {
        if (index + 2 >= value.length) return false
        if (!value[index + 1].isAsciiHexDigit() || !value[index + 2].isAsciiHexDigit()) return false
        index = value.indexOf('%', index + 3)
    }
    return true
}

private fun Char.isAsciiHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
