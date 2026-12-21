package com.hipay.card.applepay.cmp

import com.hipay.card.applepay.ApplePayOrder
import com.hipay.card.applepay.HiPayApplePayConfig
import com.hipay.card.recurring.RecurringBilling
import com.hipay.card.recurring.RecurringInterval
import com.hipay.card.recurring.RecurringPlan
import com.hipay.card.recurring.RecurringTerms
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The iOS subscription functions reach the shared flow, whose checks run before any sheet or call. It
 * also links the recurring builder into this test binary, which the iOS 15 gate inspects.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionDelegationTest {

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

    @BeforeTest
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun subscription_malformedReferenceDate_validationBeforeTheSheet() = runTest {
        val order = ApplePayOrder("AP-1", "9.99", "EUR", "FR", "d", "hipaydemo")
        val e = assertFailsWith<HiPayException> {
            runApplePaySubscription(config, applePayConfig, order, terms, "20/10/2026")
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: referenceDate must be a YYYY-MM-DD date", e.message)
    }

    @Test
    fun subscriptionTokenOnly_malformedReferenceDate_validationBeforeTheSheet() = runTest {
        val e = assertFailsWith<HiPayException> {
            runApplePaySubscriptionTokenOnly(config, applePayConfig, terms, "2026-10-2", "EUR", "FR")
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay recurring: referenceDate must be a YYYY-MM-DD date", e.message)
    }
}
