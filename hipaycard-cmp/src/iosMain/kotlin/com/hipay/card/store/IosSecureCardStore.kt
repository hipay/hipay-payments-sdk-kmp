// PCI: com.hipay.card path — NEVER log here, never expose the raw PAN or token.
@file:OptIn(HiPayInternalApi::class)

package com.hipay.card.store

import com.hipay.core.HiPayConfig
import com.hipay.core.monitoring.HiPayInternalApi
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarIdentifierGregorian
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSLock
import platform.Foundation.NSUserDefaults

// The Keychain primitive, [IosSecureCardStore], lives in :hipaycore: the pending-payment store uses it too.
internal const val SAVED_CARDS_LAUNCHED_KEY = "com.hipay.savedcards.launched"

/**
 * Assemble a ready [SecureCardStore] for CMP-iOS: the Keychain [IosSecureCardStore] + an
 * `NSCalendar`-based clock. Runs a one-time first-launch purge of ALL namespaces — the iOS Keychain
 * survives app uninstall, so without it a reinstall would resurrect the previous install's saved
 * cards; the `NSUserDefaults` flag IS wiped on uninstall, which is exactly the fresh-install
 * detector. [HiPayConfig] carries no one-click reference — enabling one-click is the UI layer's
 * opt-in. Call from a single background thread (the store it returns is not thread-safe).
 */
// Serializes the first-launch check-purge-arm section across concurrent factory calls.
private val firstLaunchLock = NSLock()

public fun createSecureCardStore(config: HiPayConfig): SecureCardStore {
    val defaults = NSUserDefaults.standardUserDefaults
    firstLaunchLock.lock()
    try {
        // The flag is armed ONLY after a successful sweep: a transient failure (e.g. a background
        // first launch before the device's first unlock) leaves it unset, so the purge retries on
        // the next launch instead of latching stale items in forever.
        if (!defaults.boolForKey(SAVED_CARDS_LAUNCHED_KEY) && purgeAllSavedCardItems()) {
            defaults.setBool(true, SAVED_CARDS_LAUNCHED_KEY)
        }
    } finally {
        firstLaunchLock.unlock()
    }
    return SecureCardStore(
        IosSecureCardStore(secureCardStoreNamespace(config)),
        currentYearMonth = { iosYearMonth() },
    )
}

private fun iosYearMonth(): YearMonth {
    // Pinned Gregorian: the user's calendar (Thai Buddhist year 2569, Japanese era…) would put the
    // year outside the store's plausibility window and silently disable the expiry purge.
    val calendar = NSCalendar(calendarIdentifier = NSCalendarIdentifierGregorian)
    val components = calendar.components(
        NSCalendarUnitYear or NSCalendarUnitMonth,
        fromDate = NSDate(),
    )
    return YearMonth(components.year.toInt(), components.month.toInt())
}
