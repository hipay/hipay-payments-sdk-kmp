package com.hipay.card.applepay.cmp

import com.hipay.card.applepay.ApplePayOrder
import com.hipay.card.applepay.HiPayApplePayConfig
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Apple Pay does not exist on Android: the authorization refuses loudly, as the sale does. */
class AuthorizationAndroidTest {

    @Test
    fun authorize_throwsUnsupportedOperation() = runTest {
        val e = assertFailsWith<UnsupportedOperationException> {
            authorizeHiPayApplePayPayment(
                HiPayConfig("user", "pass", Environment.STAGE),
                HiPayApplePayConfig("merchant.x", "p12pass", "MyShop"),
                ApplePayOrder("AP-1", "9.99", "EUR", "FR", "d", "hipaydemo"),
            )
        }
        assertEquals("Apple Pay is available on iOS only", e.message)
    }
}
