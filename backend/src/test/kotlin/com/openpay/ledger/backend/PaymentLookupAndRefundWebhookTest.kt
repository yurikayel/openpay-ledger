package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentRefundedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.PaymentSummaryDto
import com.openpay.ledger.backend.model.RefundRequestDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundOutcome
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.webhook.HmacSigner
import com.openpay.ledger.backend.webhook.KtorWebhookTransport
import com.openpay.ledger.backend.webhook.OutboxWorker
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import com.openpay.ledger.backend.webhook.WebhookDispatcher
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaymentLookupAndRefundWebhookTest {
    private val adminKey = "test-admin-lookup-key"
    private val adminConfig = AdminAuthConfig(apiKey = adminKey)
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val payments = PaymentRepository(outbox = outbox, ledger = ledger)
    private val refunds = RefundRepository(outbox = outbox, ledger = ledger)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_lookup_wh",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        transaction {
            accountId = UUID.randomUUID()
            AccountsTable.insert {
                it[id] = accountId
                it[ownerName] = "Lookup Holder"
                it[email] = "lookup-${UUID.randomUUID()}@example.test"
                it[balance] = 0L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun lookupPaymentEnforcesFailClosedAuthWhenUnconfigured() = testApplication {
        val paymentId = fundAndPay(5_000L, 1_500L, "lookup-fc-pay")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = LedgerMetrics(),
                adminAuthConfig = AdminAuthConfig(apiKey = null, allowInsecureAdmin = false),
            )
        }

        val resp = client.get("/api/v1/payments/$paymentId")
        assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
    }

    @Test
    fun lookupPaymentReturnsSummaryWithoutInternalFieldsAndValidatesAuthAndErrors() = testApplication {
        val paymentId = fundAndPay(10_000L, 2_750L, "secret-idem-key-xyz")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = LedgerMetrics(),
                adminAuthConfig = adminConfig,
            )
        }

        assertLookupAuthAndInputErrors(paymentId)

        val completedResp = client.get("/api/v1/payments/$paymentId") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, completedResp.status)
        val rawBody = completedResp.bodyAsText()
        assertFalse(rawBody.contains("idempotencyKey"), "Summary must not expose idempotencyKey: $rawBody")
        assertFalse(rawBody.contains("secret-idem-key-xyz"), "Summary must not leak key value: $rawBody")
        assertPaymentSummary(json.decodeFromString(PaymentSummaryDto.serializer(), rawBody), paymentId, "COMPLETED")

        assertTrue(refunds.refund(paymentId, "lookup-refund-1", null, actor = "admin:api-key:ops") is RefundOutcome.Refunded)

        val refundedResp = client.get("/api/v1/payments/$paymentId") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, refundedResp.status)
        val refundedSummary = json.decodeFromString(PaymentSummaryDto.serializer(), refundedResp.bodyAsText())
        assertEquals("REFUNDED", refundedSummary.status)
    }

    @Test
    fun paymentRefundedOutboxEventIsDeliveredViaOutboxWorkerWithValidHmacSignature() {
        val secret = "whsec_refund_test_secret"
        val requestId = "req-refund-wh-99"
        val paymentId = fundAndPay(8_000L, 3_200L, "wh-ref-pay-1")
        // Mark payment.completed outbox event as already sent so the worker only dispatches PAYMENT_REFUNDED.
        val paymentEvent = outbox.fetchPending(now = OffsetDateTime.now().plusSeconds(1), limit = 10).single()
        outbox.markSent(UUID.fromString(paymentEvent.id), OffsetDateTime.now())

        val outcome = refunds.refund(
            paymentId = paymentId,
            headerKey = "wh-ref-idem-1",
            request = RefundRequestDto(reason = "Customer cancellation"),
            actor = "admin:api-key:ops",
            requestId = requestId,
        )
        assertTrue(outcome is RefundOutcome.Refunded)
        val refundEvent = outbox.fetchPending(now = OffsetDateTime.now().plusSeconds(1), limit = 10).single()
        assertEquals("PAYMENT_REFUNDED", refundEvent.eventType)

        val delivered = CountDownLatch(1)
        val capture = WebhookCapture()
        val transport = createCapturingTransport(delivered, capture)
        val dispatcher = WebhookDispatcher(outbox = outbox, transport = transport, signingSecret = secret)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val worker = OutboxWorker(dispatcher = dispatcher, pollIntervalMs = 25L, batchSize = 10, onClose = { transport.close() })
        try {
            worker.start(scope)
            assertTrue(delivered.await(5, TimeUnit.SECONDS), "Expected OutboxWorker to deliver PAYMENT_REFUNDED")
            awaitEventStatus(UUID.fromString(refundEvent.id), OutboxEventStatus.SENT)
        } finally {
            worker.stop()
            scope.cancel()
        }

        assertRefundWebhookDelivery(refundEvent, paymentId, requestId, capture, secret)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.assertLookupAuthAndInputErrors(paymentId: UUID) {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/payments/$paymentId").status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/v1/payments/$paymentId") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/v1/payments/not-a-uuid") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/payments/${UUID.randomUUID()}") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            }.status,
        )
    }

    private fun assertPaymentSummary(summary: PaymentSummaryDto, paymentId: UUID, expectedStatus: String) {
        assertEquals(paymentId.toString(), summary.id)
        assertEquals(accountId.toString(), summary.accountId)
        assertEquals("DEBIT", summary.type)
        assertEquals(2_750L, summary.amountCents)
        assertEquals(expectedStatus, summary.status)
        assertEquals("Merchant", summary.counterparty)
        assertTrue(summary.createdAt.isNotBlank())
    }

    private class WebhookCapture {
        val method = AtomicReference<HttpMethod?>()
        val signature = AtomicReference("")
        val eventId = AtomicReference("")
        val eventType = AtomicReference("")
        val body = AtomicReference("")
    }

    private fun createCapturingTransport(delivered: CountDownLatch, capture: WebhookCapture): KtorWebhookTransport {
        val mockEngine = MockEngine { request ->
            capture.method.set(request.method)
            capture.signature.set(request.headers[KtorWebhookTransport.HEADER_SIGNATURE].orEmpty())
            capture.eventId.set(request.headers[KtorWebhookTransport.HEADER_EVENT_ID].orEmpty())
            capture.eventType.set(request.headers[KtorWebhookTransport.HEADER_EVENT_TYPE].orEmpty())
            capture.body.set((request.body as TextContent).text)
            delivered.countDown()
            respond(
                content = "accepted",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
            )
        }
        return KtorWebhookTransport(
            targetUrl = "https://webhook.example.test/openpay-refund",
            httpClient = HttpClient(mockEngine),
            ownsClient = true,
        )
    }

    private fun assertRefundWebhookDelivery(
        refundEvent: com.openpay.ledger.backend.model.OutboxEventDto,
        paymentId: UUID,
        requestId: String,
        capture: WebhookCapture,
        secret: String,
    ) {
        assertEquals(HttpMethod.Post, capture.method.get())
        assertEquals(refundEvent.id, capture.eventId.get())
        assertEquals("PAYMENT_REFUNDED", capture.eventType.get())

        val body = capture.body.get()
        val sig = capture.signature.get()
        assertEquals(refundEvent.payload, body)
        assertTrue(HmacSigner.verify(body, secret, sig), "HMAC signature must verify exact JSON body")
        assertFalse(HmacSigner.verify(body.replace("3200", "9999"), secret, sig), "Tampered JSON body must fail HMAC")

        val payload = json.decodeFromString(PaymentRefundedPayload.serializer(), body)
        assertEquals(paymentId.toString(), payload.paymentId)
        assertEquals(accountId.toString(), payload.accountId)
        assertEquals(3_200L, payload.amountCents)
        assertEquals(8_000L, payload.newBalanceCents)
        assertEquals("wh-ref-idem-1", payload.idempotencyKey)
        assertEquals("Customer cancellation", payload.reason)
        assertEquals(requestId, payload.requestId)
        assertEquals(OutboxEventStatus.SENT, outbox.findById(UUID.fromString(refundEvent.id))!!.status)
    }

    private fun fundAndPay(fundCents: Long, payCents: Long, payKey: String): UUID {
        payments.credit(accountId, fundCents, "$payKey-fund", "Funding")
        val result = payments.pay(
            PaymentRequestDto(accountId.toString(), payCents, "Merchant", payKey),
            headerKey = payKey,
        )
        return UUID.fromString(result.transactionId)
    }

    private fun awaitEventStatus(eventId: UUID, expected: OutboxEventStatus, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (outbox.findById(eventId)?.status == expected) return
            Thread.sleep(15L)
        }
        assertEquals(expected, outbox.findById(eventId)?.status, "Timed out waiting for event $eventId -> $expected")
    }
}
