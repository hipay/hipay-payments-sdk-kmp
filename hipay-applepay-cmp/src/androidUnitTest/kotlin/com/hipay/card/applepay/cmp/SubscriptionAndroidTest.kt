package com.hipay.card.applepay.cmp

import com.hipay.card.applepay.ApplePayOrder
import com.hipay.card.applepay.HiPayApplePayConfig
import com.hipay.card.recurring.RecurringBilling
import com.hipay.card.recurring.RecurringInterval
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.RecurringTerms
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Apple Pay does not exist on Android: both subscription functions refuse loudly, whatever the input. */
class SubscriptionAndroidTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig("merchant.x", "p12pass", "MyShop")
    private val terms = RecurringTerms(
        RecurringPlan.SIMPLE,
        "Abonnement Demo HiPay",
        RecurringBilling("Abonnement Demo HiPay", "9.99", RecurringInterval.MONTH, 1),
        null,
        "https://demo.hipay.com/abonnement",
        "https://demo.hipay.com/notify",
    )

    @Test
    fun subscription_throwsUnsupportedOperation() = runTest {
        val order = ApplePayOrder("AP-1", "9.99", "EUR", "FR", "d", "hipaydemo")
        val e = assertFailsWith<UnsupportedOperationException> {
            runApplePaySubscription(config, applePayConfig, order, terms, "2026-10-20")
        }
        assertEquals("Apple Pay is available on iOS only", e.message)
    }

    @Test
    fun subscriptionTokenOnly_throwsUnsupportedOperation() = runTest {
        val e = assertFailsWith<UnsupportedOperationException> {
            runApplePaySubscriptionTokenOnly(config, applePayConfig, terms, "2026-10-20", "EUR", "FR")
        }
        assertEquals("Apple Pay is available on iOS only", e.message)
    }
}
