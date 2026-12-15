package com.hipay.card.applepay.cmp

import com.hipay.card.applepay.ApplePayOrder
import com.hipay.card.applepay.HiPayApplePayConfig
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

/** The iOS authorization reaches the shared flow, whose checks run before any query, sheet or call. */
@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizationDelegationTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private val applePayConfig = HiPayApplePayConfig("merchant.x", "p12pass", "MyShop")

    @BeforeTest
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun authorize_invalidOrder_validationBeforeTheSheet() = runTest {
        val order = ApplePayOrder("AP 1", "9.99", "EUR", "FR", "d", "hipaydemo")
        val e = assertFailsWith<HiPayException> { authorizeHiPayApplePayPayment(config, applePayConfig, order) }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
        assertEquals("Apple Pay order: orderId must use only ASCII letters, digits, '-', '_' or '.'", e.message)
    }

    @Test
    fun authorize_invalidConfig_validationBeforeTheSheet() = runTest {
        val order = ApplePayOrder("AP-1", "9.99", "EUR", "FR", "d", "hipaydemo")
        val e = assertFailsWith<HiPayException> {
            authorizeHiPayApplePayPayment(config, HiPayApplePayConfig("merchant.x", "", "MyShop"), order)
        }
        assertEquals(HiPayErrorCode.VALIDATION, e.code)
    }
}
