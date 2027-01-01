package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MetricsEndpointTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_metrics",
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
                it[ownerName] = "Metrics Holder"
                it[email] = "metrics-${UUID.randomUUID()}@example.test"
                it[balance] = 5_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun metricsEndpointExposesPrometheusBusinessMetricsAfterPaymentsAndCredits() = testApplication {
        val metrics = LedgerMetrics(
            outboxPendingProvider = {
                outbox.countByStatus(listOf(OutboxEventStatus.PENDING, OutboxEventStatus.FAILED))
            },
            outboxDlqProvider = {
                outbox.countByStatus(listOf(OutboxEventStatus.DEAD_LETTER))
            },
        )
        val payments = PaymentRepository(outbox = outbox, metrics = metrics)

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
            )
        }

        // Accepted payment (also enqueues 1 PENDING outbox event)
        val acceptedPayload = PaymentRequestDto(accountId.toString(), 2_000L, "Cafe", "metric-pay-1")
        val okResp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "metric-pay-1")
            setBody(json.encodeToString(PaymentRequestDto.serializer(), acceptedPayload))
        }
        assertEquals(HttpStatusCode.OK, okResp.status)

        // Idempotent replay
        val replayResp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "metric-pay-1")
            setBody(json.encodeToString(PaymentRequestDto.serializer(), acceptedPayload))
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)

        // Conflict (same key, different amount)
        val conflictPayload = PaymentRequestDto(accountId.toString(), 2_500L, "Cafe", "metric-pay-1")
        val conflictResp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", "metric-pay-1")
            setBody(json.encodeToString(PaymentRequestDto.serializer(), conflictPayload))
        }
        assertEquals(HttpStatusCode.Conflict, conflictResp.status)

        // Insufficient funds
        val overdraftPayload = PaymentRequestDto(accountId.toString(), 99_000L, "Yacht", "metric-pay-over")
        val overdraftResp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PaymentRequestDto.serializer(), overdraftPayload))
        }
        assertEquals(HttpStatusCode.BadRequest, overdraftResp.status)

        // Invalid request (non-positive amount)
        val invalidPayload = PaymentRequestDto(accountId.toString(), 0L, "Invalid", "metric-pay-zero")
        val invalidResp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(PaymentRequestDto.serializer(), invalidPayload))
        }
        assertEquals(HttpStatusCode.BadRequest, invalidResp.status)

        // Credit + dead-letter outbox event
        payments.credit(accountId, 1_000L, "metric-credit-1", "Bonus")
        val dlqId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        outbox.markDeadLetter(dlqId, "exhausted retries")

        val metricsResp = client.get("/metrics")
        assertEquals(HttpStatusCode.OK, metricsResp.status)
        val contentType = metricsResp.headers[HttpHeaders.ContentType].orEmpty()
        assertTrue(contentType.contains("text/plain"), "Unexpected content type: $contentType")
        assertTrue(contentType.contains("version=0.0.4"), "Expected Prometheus 0.0.4 content type, got: $contentType")

        val body = metricsResp.bodyAsText()
        assertMetricValue(body, """openpay_payments_total{outcome="accepted"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="idempotent"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="conflict"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="insufficient_funds"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="invalid"}""", "1.0")
        assertMetricValue(body, "openpay_credits_total", "1.0")
        assertMetricValue(body, "openpay_outbox_pending", "1.0")
        assertMetricValue(body, "openpay_outbox_dlq", "1.0")
    }

    @Test
    fun paymentPayloadMismatchesReturn409AndIncrementConflictMetric() = testApplication {
        val otherAccountId = insertActiveAccount(balanceCents = 5_000L)
        val metrics = LedgerMetrics()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
            )
        }

        val key = "metric-idem-mismatch"
        val base = PaymentRequestDto(accountId.toString(), 1_000L, "Cafe", key)
        val firstBody = postPaymentBody(base, key, HttpStatusCode.OK)
        val replayBody = postPaymentBody(base, key, HttpStatusCode.OK)
        assertEquals(firstBody, replayBody)

        postPaymentBody(base.copy(amountCents = 1_500L), key, HttpStatusCode.Conflict)
        postPaymentBody(base.copy(accountId = otherAccountId.toString()), key, HttpStatusCode.Conflict)
        postPaymentBody(base.copy(counterparty = "Casino"), key, HttpStatusCode.Conflict)

        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(4_000L, currentBalance(accountId))
        assertEquals(5_000L, currentBalance(otherAccountId))

        val body = client.get("/metrics").bodyAsText()
        assertMetricValue(body, """openpay_payments_total{outcome="accepted"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="idempotent"}""", "1.0")
        assertMetricValue(body, """openpay_payments_total{outcome="conflict"}""", "3.0")
    }

    private fun insertActiveAccount(balanceCents: Long): UUID {
        val id = UUID.randomUUID()
        transaction {
            AccountsTable.insert {
                it[AccountsTable.id] = id
                it[ownerName] = "Other Holder"
                it[email] = "other-${UUID.randomUUID()}@example.test"
                it[balance] = balanceCents
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
        return id
    }

    private fun currentBalance(id: UUID): Long = transaction {
        AccountsTable.selectAll().where { AccountsTable.id eq id }.first()[AccountsTable.balance]
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.postPaymentBody(
        payload: PaymentRequestDto,
        key: String,
        expectedStatus: HttpStatusCode,
    ): String {
        val resp = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", key)
            setBody(json.encodeToString(PaymentRequestDto.serializer(), payload))
        }
        assertEquals(expectedStatus, resp.status)
        return resp.bodyAsText()
    }

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
