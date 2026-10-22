// PCI: com.hipay.card path — never log here.
package com.hipay.card.applepay

import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSDateComponents
import platform.Foundation.NSTimeZone
import platform.Foundation.systemTimeZone

/** Today's date on the device, read with the Gregorian calendar whatever the device's own calendar. */
internal fun todayLocalGregorian(timeZone: NSTimeZone = NSTimeZone.systemTimeZone): HiPayDate {
    val components = gregorian(timeZone).components(
        NSCalendarUnitYear or NSCalendarUnitMonth or NSCalendarUnitDay,
        fromDate = NSDate(),
    )
    return HiPayDate(components.year.toInt(), components.month.toInt(), components.day.toInt())
}

/** The day at 12:00 local time: a daylight-saving shift can then never move the displayed day. */
internal fun HiPayDate.toNoonDate(timeZone: NSTimeZone = NSTimeZone.systemTimeZone): NSDate {
    val components = NSDateComponents()
    components.year = year.toLong()
    components.month = month.toLong()
    components.day = day.toLong()
    components.hour = 12
    // The date was validated in shared code, so the calendar always resolves it.
    return requireNotNull(gregorian(timeZone).dateFromComponents(components))
}

// Explicit Gregorian: a Buddhist or Japanese device calendar would otherwise shift the year.
private fun gregorian(timeZone: NSTimeZone): NSCalendar {
    val calendar = requireNotNull(NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian))
    calendar.timeZone = timeZone
    return calendar
}
