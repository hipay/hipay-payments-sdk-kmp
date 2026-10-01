package com.hipay.card.cmp

import com.hipay.card.model.CardToken
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.Transaction
import com.hipay.core.gateway.model.TransactionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A token authorization answered `forwarding` goes through the controller's 3DS resolution. Here only:
 * the Android launcher closes the challenge at once (no callback), where the iOS one would open a
 * real authentication session.
 */
@OptIn(HiPayExperimentalApi::class)
class CmpAuthorizeTokenThreeDSTest {

    @Test
    fun aForwardingAnswerIsResolvedByThe3DSPathAndTheFinalTransactionReturned() = runTest {
        val c = CmpCardController(HiPayConfig("cmp-3ds-test-user", "pw", Environment.STAGE), scope = CoroutineScope(Dispatchers.Unconfined))
        c.orderResolver = { _, _ -> Transaction("forwarding", forwardUrl = "https://stage-secure.example/3ds") }
        val token = CardToken(token = "a".repeat(64), multiUse = 0, brand = "VISA")

        val result = c.authorize(token, orderId = "AUTH-3DS", amount = "1.00", description = "d", redirectScheme = "hipaydemo")

        // No callback and no reference: reconciled to an indeterminate PENDING, never the raw forwarding.
        assertEquals(TransactionState.PENDING, result.transaction.state)
        assertNull(result.transactionReference)
        assertEquals(token.token, result.token)
        assertEquals("AUTH-3DS", c.authorizations.value.single().orderId)
    }
}
