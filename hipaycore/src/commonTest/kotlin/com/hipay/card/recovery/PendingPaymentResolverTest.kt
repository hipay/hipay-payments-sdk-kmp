package com.hipay.card.recovery

import com.hipay.core.Environment
import com.hipay.core.HiPayConfig
import com.hipay.core.HiPayException
import com.hipay.core.gateway.GatewayClient
import com.hipay.core.gateway.model.Operation
import com.hipay.core.gateway.model.OrderRequest
import com.hipay.core.gateway.model.TransactionState
import com.hipay.core.monitoring.HiPayInternalApi
import com.hipay.golden.GOLDEN_ORDER_RESPONSE
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingPaymentResolverTest {

    private val config = HiPayConfig("user", "pass", Environment.STAGE)
    private var clock = 1_000_000L
    private val store = PendingPaymentStore(FakeRawSecureStore(), { clock })

    private fun order(id: String = "ORDER-1", operation: Operation = Operation.SALE) = OrderRequest(
        orderId = id,
        operation = operation,
        paymentProduct = "visa",
        amount = "1.00",
        description = "d",
        acceptUrl = "a://x", declineUrl = "a://x", pendingUrl = "a://x",
        exceptionUrl = "a://x", cancelUrl = "a://x",
        cardToken = "tok",
    )

    private fun json(body: String) =
        MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }

    private fun resolver(engine: MockEngine) = PendingPaymentResolver(store, GatewayClient(config, engine, store))

    /**
     * A gateway that answers the order as pending, then the transaction read with [thenState].
     *
     * The client this engine is given also carries the checkout-data sender, so the analytics posts
     * ride the same engine — [seen] keeps the gateway calls only, or an assertion on "the last
     * request" would race a fire-and-forget event.
     */
    private fun twoStepEngine(thenState: String, seen: MutableList<HttpRequestData> = mutableListOf()) =
        MockEngine { request ->
            if (!request.url.host.endsWith("data.hipay.com")) seen += request
            val body = if (request.url.encodedPath.contains("/transaction/")) {
                """{"transaction":{"state":"$thenState","status":"116","transactionReference":"800000000001"}}"""
            } else {
                """{"state":"pending","status":"116","transactionReference":"800000000001"}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }

    @Test
    fun anUnknownOrderIsNotOurs() = runTest {
        assertNull(resolver(json(GOLDEN_ORDER_RESPONSE)).refreshPayment("NEVER-LAUNCHED"))
    }

    @Test
    fun refreshingReadsTheCurrentStateFromTheHostsOwnOrderId() = runTest {
        val seen = mutableListOf<HttpRequestData>()
        val engine = twoStepEngine("completed", seen)
        val resolver = resolver(engine)
        GatewayClient(config, engine, store).requestNewOrder(order())

        val refreshed = resolver.refreshPayment("ORDER-1")

        assertEquals(TransactionState.COMPLETED, refreshed?.lastState)
        // The host asked with its own id; the reference was used internally and never handed back.
        assertTrue(seen.last().url.encodedPath.endsWith("/transaction/800000000001"))
        assertFalse(refreshed.toString().contains("800000000001"))
    }

    @Test
    fun aTerminalAnswerDoesNotDeleteTheEntry() = runTest {
        val engine = twoStepEngine("completed")
        val resolver = resolver(engine)
        GatewayClient(config, engine, store).requestNewOrder(order())

        resolver.refreshPayment("ORDER-1")

        // Only acknowledge or the lifetime removes it: a host may still die before its own bookkeeping.
        assertEquals(1, resolver.unresolvedPayments().size)
        assertTrue(resolver.acknowledge("ORDER-1"))
        assertTrue(resolver.unresolvedPayments().isEmpty())
    }

    @Test
    fun anOrderWhoseResponseWasLostIsFoundFromTheOrderIdItself() = runTest {
        val lost = MockEngine { throw IllegalStateException("connection lost") }
        assertFailsWith<HiPayException> { GatewayClient(config, lost, store).requestNewOrder(order()) }
        assertFalse(store.unresolvedPayments().single().referenceKnown, "no reference was ever stored")

        val seen = mutableListOf<HttpRequestData>()
        val byOrderId = MockEngine { request ->
            seen += request
            respond(
                """{"transaction":{"state":"completed","status":"118","transactionReference":"800000000001"}}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        val refreshed = resolver(byOrderId).refreshPayment("ORDER-1", signature = "sig")

        // The window between sending an order and losing its response is recoverable: the gateway
        // finds the transaction from the merchant's own id.
        assertEquals(TransactionState.COMPLETED, refreshed?.lastState)
        assertTrue(seen.single().url.encodedQuery.contains("orderid=ORDER-1"), seen.single().url.toString())
        // And the reference it answered is kept, so the next read goes direct.
        assertTrue(store.unresolvedPayments().single().referenceKnown)
    }

    @Test
    fun anUnreachableGatewayRaisesRatherThanInventAnOutcome() = runTest {
        val orderEngine = twoStepEngine("completed")
        GatewayClient(config, orderEngine, store).requestNewOrder(order())
        val downEngine = MockEngine { throw IllegalStateException("connection lost") }

        assertFailsWith<HiPayException> { resolver(downEngine).refreshPayment("ORDER-1") }

        // The entry survives, so the question can be asked again.
        assertEquals(1, store.unresolvedPayments().size)
    }

    @Test
    fun aHostRefreshKeepsAnAuthorizedOrderOpenUntilItIsCaptured() = runTest {
        var status = "116"
        val engine = MockEngine { request ->
            val body = if (request.url.encodedPath.contains("/transaction/")) {
                """{"transaction":{"state":"completed","status":"$status","transactionReference":"800000000001"}}"""
            } else {
                """{"state":"completed","status":"116","transactionReference":"800000000001"}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        GatewayClient(config, engine, store).requestNewOrder(order(operation = Operation.AUTHORIZATION))
        assertTrue(store.unresolvedPayments().single().isOpen, "the order's own answer keeps it open")

        assertTrue(resolver(engine).refreshPayment("ORDER-1")!!.isOpen, "still 116")

        status = "118"
        assertFalse(resolver(engine).refreshPayment("ORDER-1")!!.isOpen, "captured")
    }

    // A closed authorization never reopens, but a refresh moves it from one final status to another.
    @Test
    fun aRefreshMovesAClosedAuthorizationBetweenFinalStatusesButNeverReopensIt() = runTest {
        var readStatus = "119"
        val engine = MockEngine { request ->
            val body = if (request.url.encodedPath.contains("/transaction/")) {
                """{"transaction":{"state":"completed","status":"$readStatus","transactionReference":"800000000001"}}"""
            } else {
                """{"state":"completed","status":"116","transactionReference":"800000000001"}"""
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        GatewayClient(config, engine, store).requestNewOrder(order(operation = Operation.AUTHORIZATION))

        val refunded = resolver(engine).refreshPayment("ORDER-1")!!
        assertFalse(refunded.isOpen)
        assertEquals("119", refunded.status)

        readStatus = "118"
        val captured = resolver(engine).refreshPayment("ORDER-1")!!
        assertFalse(captured.isOpen)
        assertEquals("118", captured.status)

        readStatus = "116"
        val stale = resolver(engine).refreshPayment("ORDER-1")!!
        assertFalse(stale.isOpen, "never reopened")
        assertEquals("118", stale.status)
    }

    @OptIn(HiPayInternalApi::class)
    @Test
    fun thePollerReadThrowsWhenTheStoreCannotAnswer() = runTest {
        val unreadable = PendingPaymentStore(FakeRawSecureStore(failRead = true), { clock })
        val resolver = PendingPaymentResolver(unreadable, GatewayClient(config, json(GOLDEN_ORDER_RESPONSE), unreadable))

        // The host's read says "not ours"; the poller's must not, or it would drop a live order.
        assertNull(resolver.refreshPayment("ORDER-1"))
        assertFailsWith<RuntimeException> { resolver.refreshTracked("ORDER-1", null) }
    }
}
