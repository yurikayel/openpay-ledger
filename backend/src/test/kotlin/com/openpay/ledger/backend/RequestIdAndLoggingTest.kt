package com.openpay.ledger.backend

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.PaymentCompletedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.observability.RequestId
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Headers
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RequestIdAndLoggingTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private val adminKey = "super-secret-admin-key-do-not-log"
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_request_id",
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
                it[ownerName] = "Trace Holder"
                it[email] = "trace-${UUID.randomUUID()}@example.test"
                it[balance] = 10_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun sanitizeRejectsCrlfSpacesOversizedAndDuplicates() {
        assertEquals("req_123.abc-XYZ", RequestId.sanitizeOrNull("req_123.abc-XYZ"))
        assertEquals("a".repeat(64), RequestId.sanitizeOrNull("a".repeat(64)))
        assertNull(RequestId.sanitizeOrNull(null))
        assertNull(RequestId.sanitizeOrNull(""))
        assertNull(RequestId.sanitizeOrNull("a".repeat(65)))
        assertNull(RequestId.sanitizeOrNull("req\r\ninjected"))
        assertNull(RequestId.sanitizeOrNull("req\ninjected"))
        assertNull(RequestId.sanitizeOrNull("req with spaces"))
        assertNull(RequestId.sanitizeOrNull("req<script>"))
        assertNull(RequestId.sanitizeOrNull("req/slash"))
        val dupHeaders = Headers.build {
            append(RequestId.HEADER_NAME, "valid-1")
            append(RequestId.HEADER_NAME, "valid-2")
        }
        assertNull(RequestId.extractFromHeaders(dupHeaders))
        val invalidHeaders = Headers.build {
            append(RequestId.HEADER_NAME, "bad value <script>")
        }
        assertNull(RequestId.extractFromHeaders(invalidHeaders))
        assertFalse(RequestId.isValid("req\r\ninjected"))
    }

    @Test
    fun formatAccessLogSanitizesControlCharsAndContainsRequiredFields() {
        val line = RequestId.formatAccessLog(
            requestId = "req-42",
            method = "GET",
            path = "/api/v1/accounts\r\nforged=1",
            status = 200,
            durationMs = 17L,
        )
        assertEquals(
            "requestId=req-42 method=GET path=/api/v1/accounts__forged=1 status=200 durationMs=17",
            line,
        )
        val fallback = RequestId.formatAccessLog(
            requestId = "bad\r\nid",
            method = "POST",
            path = "/api/v1/payments",
            status = null,
            durationMs = null,
        )
        assertEquals(
            "requestId=none method=POST path=/api/v1/payments status=-1 durationMs=-1",
            fallback,
        )
    }

    @Test
    fun validRequestIdIsEchoedAndPropagatedToOutboxPayload() = testApplication {
        val traceId = "Trace-2026.01_OK"
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
            )
        }
        val payload = PaymentRequestDto(accountId.toString(), 1_200L, "Cafe", "req-id-pay-1")
        val response = client.post("/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header(RequestId.HEADER_NAME, traceId)
            setBody(json.encodeToString(PaymentRequestDto.serializer(), payload))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(traceId, response.headers[RequestId.HEADER_NAME])
        val events = outbox.fetchPending(now = OffsetDateTime.now().plusSeconds(1), limit = 10)
        assertEquals(1, events.size)
        val decoded = json.decodeFromString(PaymentCompletedPayload.serializer(), events.single().payload)
        assertEquals(traceId, decoded.requestId)
    }

    @Test
    fun missingOrInvalidRequestIdIsReplacedWithGeneratedUuid() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
            )
        }
        val missingResp = client.get("/health")
        val generatedFromMissing = missingResp.headers[RequestId.HEADER_NAME]
        assertEquals(HttpStatusCode.OK, missingResp.status)
        assertTrue(isUuid(generatedFromMissing), "Expected UUID, got: $generatedFromMissing")

        val badHeader = "bad value <script>;drop table"
        val invalidResp = client.get("/health") {
            header(RequestId.HEADER_NAME, badHeader)
        }
        val generatedFromInvalid = invalidResp.headers[RequestId.HEADER_NAME]
        assertEquals(HttpStatusCode.OK, invalidResp.status)
        assertNotEquals(badHeader, generatedFromInvalid)
        assertTrue(isUuid(generatedFromInvalid), "Expected UUID, got: $generatedFromInvalid")

        val oversized = "x".repeat(65)
        val oversizedResp = client.get("/health") {
            header(RequestId.HEADER_NAME, oversized)
        }
        val generatedFromOversized = oversizedResp.headers[RequestId.HEADER_NAME]
        assertNotEquals(oversized, generatedFromOversized)
        assertTrue(isUuid(generatedFromOversized), "Expected UUID, got: $generatedFromOversized")
    }

    @Test
    fun callLoggingWritesStructuredLineWithoutLeakingAdminApiKey() = testApplication {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        rootLogger.addAppender(appender)
        try {
            application {
                module(
                    outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                    outboxRepository = outbox,
                    adminAuthConfig = AdminAuthConfig(apiKey = adminKey),
                )
            }
            val traceId = "audit-trace-007"
            val resp = client.get("/api/v1/admin/reconcile") {
                header(RequestId.HEADER_NAME, traceId)
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            assertEquals(traceId, resp.headers[RequestId.HEADER_NAME])
            val messages = appender.list.map { it.formattedMessage }
            val accessLine = messages.firstOrNull {
                it.contains("requestId=$traceId") && it.contains("path=/api/v1/admin/reconcile")
            }
            assertTrue(accessLine != null, "Expected structured access log in:\n${messages.joinToString("\n")}")
            assertTrue(accessLine.contains("method=GET"))
            assertTrue(accessLine.contains("status=200"))
            assertTrue(accessLine.contains("durationMs="))
            assertTrue(messages.none { it.contains(adminKey) }, "Admin API key must never appear in logs")
            assertFalse(accessLine.contains(AdminAuth.HEADER_ADMIN_API_KEY))
        } finally {
            rootLogger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun isUuid(value: String?): Boolean =
        value != null && runCatching { UUID.fromString(value) }.isSuccess
}
