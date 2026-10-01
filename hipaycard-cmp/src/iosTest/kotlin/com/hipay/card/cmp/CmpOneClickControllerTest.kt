// A HiPayException can only be built inside the core: its constructor is internal there.
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.hipay.card.cmp

import com.hipay.card.PaymentPhase
import com.hipay.card.model.CardToken
import com.hipay.card.recovery.createPendingPaymentStore
import com.hipay.card.store.OneClickError
import com.hipay.card.store.OneClickErrorReason
import com.hipay.card.store.SavedCard
import com.hipay.card.store.createSecureCardStore
import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayErrorCode
import com.hipay.core.HiPayException
import com.hipay.core.HiPayExperimentalApi
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.Transaction
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking

/**
 * One-click load + selection on the shared controller against the REAL simulator Keychain
 * (no fake). No network: nothing here reaches the gateway.
 */
class CmpOneClickControllerTest {

    private val config = HiPayConfig("cmp-oneclick-test-user", "pw", Environment.STAGE)

    @AfterTest
    fun tearDown() {
        runCatching { createSecureCardStore(config).clearAll() }
        runCatching {
            val recovery = createPendingPaymentStore(config)
            recovery.unresolvedPayments().forEach { recovery.acknowledge(it.orderId) }
        }
    }

    private fun seedCard() {
        val card = SavedCard(
            token = "t".repeat(64), maskedPan = "411111xxxxxx1111", network = "VISA",
            holder = "JANE DOE", expiryMonth = "12", expiryYear = "2031",
        )
        assertTrue(createSecureCardStore(config).save(card, consentGiven = true))
    }

    /** Seeds 3 distinct cards in order, so the store's MRU-first list is [3333, 2222, 1111]. */
    private fun seedCards() {
        val store = createSecureCardStore(config)
        listOf(
            Triple("411111xxxxxx1111", "VISA", "CARD ONE"),
            Triple("510510xxxxxx2222", "MASTERCARD", "CARD TWO"),
            Triple("411111xxxxxx3333", "VISA", "CARD THREE"),
        ).forEachIndexed { i, (pan, net, holder) ->
            assertTrue(
                store.save(
                    SavedCard(
                        token = i.toString().repeat(64), maskedPan = pan, network = net,
                        holder = holder, expiryMonth = "12", expiryYear = "2031",
                    ),
                    consentGiven = true,
                ),
            )
        }
    }

    @Test
    fun refresh_loadsAndPreselectsTheSavedCard() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        assertEquals("411111xxxxxx1111", assertNotNull(c.selectedSavedCard).maskedPan)
        assertNotNull(c.selectedSavedCard)
        assertTrue(c.canPay) // one tap away, fields empty
    }

    @Test
    fun refresh_withoutCards_selectsTheNewCardBranch() = runBlocking {
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        kotlin.test.assertNull(c.selectedSavedCard)
        assertFalse(c.canPay)
    }

    @Test
    fun refresh_loadsMultipleCardsMruFirst_andSelectingAnotherMovesSelection() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        assertEquals(3, c.savedCards.size)
        // MRU-first: the last saved card (3333) is index 0 and pre-selected.
        assertEquals("411111xxxxxx3333", c.savedCards.first().maskedPan)
        assertEquals(c.savedCards.first(), c.selectedSavedCard)
        // Selecting another card moves the selection to it.
        c.selectSavedCard(c.savedCards[1])
        assertEquals(c.savedCards[1], c.selectedSavedCard)
        assertTrue(c.canPay)
    }

    @Test
    fun selectSavedCard_ignoresACardNotInTheList() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val preselected = c.selectedSavedCard
        val foreign = SavedCard(
            token = "z".repeat(64), maskedPan = "400000xxxxxx9999", network = "VISA",
            holder = "NOT SAVED", expiryMonth = "12", expiryYear = "2031",
        )
        c.selectSavedCard(foreign)
        assertEquals(preselected, c.selectedSavedCard) // unchanged — foreign card rejected
    }

    @Test
    fun selectionRoundTrip_preservesTypedFieldValues() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        c.selectNewCard()
        c.onHolderChange("marie martin")
        c.selectSavedCard(c.savedCards.first())
        assertNotNull(c.selectedSavedCard)
        assertEquals("MARIE MARTIN", c.holder) // preserved (and uppercased by the handler)
    }

    // ---- One-click decline recovery: the transient observable error ----
    // Failure states that would need a gateway stub (declined / token-invalid) are driven
    // through the controller's internal outcome seam; the real payWithSavedCard failure
    // wiring is covered by the unauthenticated-gateway test at the end.

    @Test
    fun oneClickError_isClearedOnAnySelectionChange() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        c.lastOneClickError = OneClickError(c.savedCards.first(), OneClickErrorReason.DECLINED)
        c.selectSavedCard(c.savedCards[1]) // switching card = a fresh intent
        assertNull(c.lastOneClickError)

        c.lastOneClickError = OneClickError(c.savedCards.first(), OneClickErrorReason.THREE_DS_FAILED)
        c.selectNewCard()
        assertNull(c.lastOneClickError)
    }

    @Test
    fun oneClickError_isClearedOnANewCardFieldEdit() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        listOf<(String) -> Unit>(
            c::onHolderChange, c::onNumberChange, c::onExpiryChange, c::onCvcChange,
        ).forEach { edit ->
            c.lastOneClickError = OneClickError(c.savedCards.first(), OneClickErrorReason.GENERIC)
            edit("4")
            assertNull(c.lastOneClickError)
        }
    }

    @Test
    fun oneClickError_survivesARefreshWhileTheCardIsListed_dropsWhenItIsGone() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = c.savedCards.first()
        c.lastOneClickError = OneClickError(card, OneClickErrorReason.DECLINED)
        // Still listed → still the last failure: an app-foreground refresh keeps it.
        c.refreshSavedCards()
        assertEquals(OneClickErrorReason.DECLINED, c.lastOneClickError?.reason)
        // Gone from the store (e.g. purged elsewhere) → the refresh drops the stale error.
        createSecureCardStore(config).delete(card)
        c.refreshSavedCards()
        assertNull(c.lastOneClickError)
    }

    @Test
    fun deletingTheErroredCard_clearsTheError() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = c.savedCards.first()
        c.lastOneClickError = OneClickError(card, OneClickErrorReason.DECLINED)
        c.deleteSavedCard(card)
        assertNull(c.lastOneClickError) // nothing left to recover — no stale observable
    }

    @Test
    fun realPayFailure_setsGenericError_keepsTheCard_andRethrows() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = c.savedCards.first()
        // The REAL pay path against the gateway with unauthenticated credentials: whatever the
        // failure class (auth rejection or no network), it is a non-token-invalid HiPayException —
        // the contract is one observable outcome: GENERIC, card kept, exception rethrown unchanged.
        try {
            c.payWithSavedCard(
                card = card,
                orderId = "TEST-DECLINE-CMP",
                amount = "1.00",
                description = "decline recovery harness",
                redirectScheme = "hipaytest",
            )
            fail("expected the unauthenticated order to throw")
        } catch (e: HiPayException) {
            // rethrown unchanged — the host contract is intact
        }
        val error = c.lastOneClickError
        assertEquals(OneClickErrorReason.GENERIC, error?.reason)
        assertTrue(assertNotNull(error).matches(card))
        assertTrue(card in c.savedCards) // a transient failure never purges
        assertEquals(card, c.selectedSavedCard) // still selected for a retry
        assertFalse(c.isProcessing) // the lock is released on the failure path
    }

    @Test
    fun deleteSavedCard_removesIt_withSelectionFallbacks() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val mru = assertNotNull(c.selectedSavedCard) // pre-selected MRU (3333)
        // Deleting a NON-selected card preserves the current selection.
        c.deleteSavedCard(c.savedCards[1])
        assertEquals(2, c.savedCards.size)
        assertEquals(mru, c.selectedSavedCard)
        // Deleting the SELECTED card hands the selection to the most recent card.
        c.deleteSavedCard(mru)
        assertEquals(1, c.savedCards.size)
        assertEquals(c.savedCards.first(), c.selectedSavedCard)
        // Deleting the last card yields the no-card state.
        c.deleteSavedCard(c.savedCards.first())
        assertTrue(c.savedCards.isEmpty())
        kotlin.test.assertNull(c.selectedSavedCard)
    }

    /** What the controller puts ON THE ORDER when paying from a stored token, asserted through
     *  [CmpCardController.orderResolver] — the only way in. `oneClick` once went missing from this
     *  very order and shipped, surfacing as a recurring payment. */
    @Test
    fun payWithSavedCard_ordersTheStoredTokenAsACustomerInitiatedOneClick() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)

        var captured: OrderRequest? = null
        c.orderResolver = { order, _ -> captured = order; Transaction("completed") }

        c.payWithSavedCard(
            card = card, orderId = "OC-1", amount = "12.00",
            description = "d", redirectScheme = "hipaydemo",
        )

        val order = assertNotNull(captured)
        assertEquals("OC-1", order.orderId)
        assertEquals(card.token, order.cardToken)
        // Declared on EVERY payment made from a stored token, not only on the enrolling order.
        assertTrue(order.oneClick)
        // Customer-initiated: a recurring payment would be eci 9 plus recurring_payment, and the
        // SDK sends neither.
        assertEquals(7, order.eci)
    }

    /** `pay(...)` with a card selected must route to the stored token rather than tokenize, and it
     *  must carry its arguments across that delegation — a silent drop there is invisible to the host. */
    @Test
    fun pay_withASelectedCard_delegatesToTheStoredTokenPath() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)

        var captured: OrderRequest? = null
        c.orderResolver = { order, _ -> captured = order; Transaction("completed") }

        c.pay(
            orderId = "OC-2", amount = "34.00",
            description = "d", redirectScheme = "hipaydemo",
        )

        val order = assertNotNull(captured)
        assertEquals("OC-2", order.orderId)
        assertEquals("34.00", order.amount)
        assertEquals(card.token, order.cardToken)   // the stored token, so no tokenization happened
        assertTrue(order.oneClick)
    }

    // ---- The new-card row toggles both ways ----

    @Test
    fun collapseNewCard_returnsToTheCardTheExpandWasLeftFrom() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        // Not the pre-selected MRU, so a fallback to `savedCards.first()` cannot pass by accident.
        val chosen = c.savedCards[1]
        c.selectSavedCard(chosen)

        c.selectNewCard()
        assertNull(c.selectedSavedCard)
        assertTrue(c.canCollapseNewCard)

        c.collapseNewCard()
        assertEquals(chosen, c.selectedSavedCard)
        assertFalse(c.canCollapseNewCard) // nothing left to collapse back to
    }

    /** The remembered card can be deleted while the fields are open. An inert control would look
     *  broken for a reason the payer cannot see, so it falls back to the most recent one. */
    @Test
    fun collapseNewCard_fallsBackToTheMostRecentWhenTheRememberedCardIsGone() = runBlocking {
        seedCards()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val chosen = c.savedCards[1]
        c.selectSavedCard(chosen)
        c.selectNewCard()
        c.deleteSavedCard(chosen)
        // The delete re-selected nothing (the deleted card was not the selected one — that is the
        // new-card branch), so the fields are still open.
        assertNull(c.selectedSavedCard)

        c.collapseNewCard()
        assertEquals(c.savedCards.first(), c.selectedSavedCard)
    }

    @Test
    fun collapseNewCard_isANoOpWithoutSavedCards() = runBlocking {
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        assertFalse(c.canCollapseNewCard)
        c.collapseNewCard()
        assertNull(c.selectedSavedCard) // still the new-card branch, nothing to go back to
    }

    // ---- The load-settled flag the component gates its entry fields on ----

    @Test
    fun savedCardsLoaded_isFalseUntilTheFirstLoadSettles() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        assertFalse(c.savedCardsLoaded)
        c.refreshSavedCards()
        assertTrue(c.savedCardsLoaded)
        // Set LAST, so the component never renders a settled load with the selection not yet applied.
        assertEquals("411111xxxxxx1111", assertNotNull(c.selectedSavedCard).maskedPan)
    }

    /** Fail-open: the flag means "nothing more is coming". Left false on the opted-out early exit,
     *  the component would hide its entry fields for good. */
    @Test
    fun savedCardsLoaded_settlesEvenWithOneClickOff() = runBlocking {
        val c = CmpCardController(config, oneClickEnabled = false)
        c.refreshSavedCards()
        assertTrue(c.savedCardsLoaded)
    }

    // ---- The phase a host reads to show its own progress wording ----

    @Test
    fun paymentPhase_reportsCreatingOrderDuringTheOrderCall_andIsNullAgainAtTheEnd() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        assertNull(c.paymentPhase) // idle

        // Read from INSIDE the order call: that is the only moment the phase is observable without
        // a second thread, and the saved-card path skips tokenization so it must already be here.
        var duringOrder: PaymentPhase? = null
        c.orderResolver = { _, _ -> duringOrder = c.paymentPhase; Transaction("completed") }

        c.payWithSavedCard(
            card = card, orderId = "OC-3", amount = "12.00",
            description = "d", redirectScheme = "hipaydemo",
        )

        assertEquals(PaymentPhase.CREATING_ORDER, duringOrder)
        assertNull(c.paymentPhase) // every exit releases it
    }


    // ---- Advanced mode on the one-click branch ----

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun authorize_withASelectedCard_authorizesTheStoredToken_andRecordsAnOpenEntry() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        var captured: OrderRequest? = null
        c.orderResolver = { order, _ ->
            captured = order
            Transaction("completed", status = "116", transactionReference = "800000000001")
        }

        val result = c.authorize(orderId = "OC-AUTH-1", amount = "5.00", description = "d", redirectScheme = "hipaydemo")

        val order = assertNotNull(captured)
        assertEquals(Operation.AUTHORIZATION, order.operation)
        assertTrue(order.oneClick)
        assertEquals(card.token, order.cardToken)
        assertEquals(card.token, result.token, "the stored multi-use token")
        // The store keeps it open: the backend has not captured it yet.
        val entry = c.authorizations.value.single()
        assertEquals("OC-AUTH-1", entry.orderId)
        assertEquals("116", entry.status)
        assertTrue(entry.isOpen)
        assertTrue(entry.isAuthorization)
        assertFalse(createPendingPaymentStore(config).unresolvedPayments().single().toString().contains(card.token))
    }

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun tokenize_withASelectedCard_returnsTheStoredTokenWithoutANetworkCall() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        c.tokenResolver = { fail("a saved card is never re-tokenized") }
        c.orderResolver = { _, _ -> fail("tokenize places no order") }

        val token = c.tokenize(multiUse = false)

        assertEquals(card.token, token.token)
        assertEquals(1, token.multiUse, "multiUse is ignored: the stored token is multi-use")
        assertEquals(card.maskedPan, token.pan)
    }

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun authorizeFromAToken_ignoresTheSelectedSavedCard() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        val token = CardToken(token = "b".repeat(64), multiUse = 0, brand = "mastercard")
        var captured: OrderRequest? = null
        c.orderResolver = { order, _ ->
            captured = order
            Transaction("completed", status = "116", transactionReference = "800000000002")
        }

        val result = c.authorize(token, orderId = "OC-AUTH-T", amount = "5.00", description = "d", redirectScheme = "hipaydemo")

        val order = assertNotNull(captured)
        assertEquals(token.token, order.cardToken)
        assertEquals("mastercard", order.paymentProduct)
        assertFalse(order.oneClick)
        assertEquals(token.token, result.token)
        assertEquals(card, c.selectedSavedCard, "the selection is left alone")
    }

    private fun unknownToken() = HiPayException(code = HiPayErrorCode.SERVER, message = "Unknown Token", httpStatus = 500, apiCode = 3040001)

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun authorizeFromAToken_aRejectedStoredToken_purgesThatCard_andThrowsCardNoLongerValid() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        c.orderResolver = { _, _ -> throw unknownToken() }

        val e = assertFailsWith<HiPayException> {
            c.authorize(CardToken(token = card.token, multiUse = 1, brand = "VISA"), orderId = "OC-AUTH-CNLV", amount = "5.00", description = "d", redirectScheme = "hipaydemo")
        }

        assertEquals(HiPayErrorCode.CARD_NO_LONGER_VALID, e.code)
        assertTrue(c.savedCards.isEmpty(), "purged and reloaded")
        assertNull(c.selectedSavedCard)
        assertTrue(createSecureCardStore(config).list().isEmpty())
        assertFalse(c.isProcessing)
    }

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun authorizeFromAToken_aRejectedForeignToken_isRethrown_andKeepsTheSavedCards() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        c.orderResolver = { _, _ -> throw unknownToken() }

        val e = assertFailsWith<HiPayException> {
            c.authorize(CardToken(token = "b".repeat(64), brand = "VISA"), orderId = "OC-AUTH-FOREIGN", amount = "5.00", description = "d", redirectScheme = "hipaydemo")
        }

        assertEquals(HiPayErrorCode.SERVER, e.code)
        assertEquals(card, c.selectedSavedCard)
    }

    @OptIn(HiPayExperimentalApi::class)
    @Test
    fun authorizeFromAToken_aDecline_leavesTheSelectedCardAndItsErrorAlone() = runBlocking {
        seedCard()
        val c = CmpCardController(config, oneClickEnabled = true)
        c.refreshSavedCards()
        val card = assertNotNull(c.selectedSavedCard)
        c.orderResolver = { _, _ -> Transaction("declined", status = "113", transactionReference = "800000000003") }

        c.authorize(CardToken(token = "b".repeat(64), brand = "VISA"), orderId = "OC-AUTH-DECL", amount = "5.00", description = "d", redirectScheme = "hipaydemo")

        assertEquals(card, c.selectedSavedCard)
        assertNull(c.lastOneClickError)
    }
}
