package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountJournalDto
import com.openpay.ledger.backend.model.HealthResponseDto
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.LivenessResponseDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.webhook.HmacSigner
import com.openpay.ledger.backend.webhook.KtorWebhookTransport
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import com.openpay.ledger.backend.webhook.WebhookDispatcher
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KtorWebhookTransportAndHealthTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private val payments = PaymentRepository(outbox = outbox)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_http",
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
                it[ownerName] = "API Holder"
                it[email] = "api-${UUID.randomUUID()}@example.test"
                it[balance] = 10_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun ktorWebhookTransportPostsSignedJsonAndDispatcherMarksSent() {
        val secret = "whsec_ktor_mock"
        val payload = """{"transactionId":"tx-42","amountCents":1500}"""
        val eventId = outbox.enqueue(
            OutboxDraft("payment", UUID.randomUUID(), "payment.completed", payload),
        )
        var capturedSignature = ""
        var capturedBody = ""
        var capturedEventId = ""
        var capturedEventType = ""
        var capturedMethod: HttpMethod? = null

        val mockEngine = MockEngine { request ->
            capturedMethod = request.method
            capturedSignature = request.headers[KtorWebhookTransport.HEADER_SIGNATURE].orEmpty()
            capturedEventId = request.headers[KtorWebhookTransport.HEADER_EVENT_ID].orEmpty()
            capturedEventType = request.headers[KtorWebhookTransport.HEADER_EVENT_TYPE].orEmpty()
            capturedBody = (request.body as TextContent).text
            respond(
                content = "ok",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
            )
        }

        val transport = KtorWebhookTransport(
            targetUrl = "https://webhook.example.test/openpay",
            httpClient = HttpClient(mockEngine),
            ownsClient = true,
        )
        transport.use {
            val dispatcher = WebhookDispatcher(
                outbox = outbox,
                transport = it,
                signingSecret = secret,
            )
            val summary = dispatcher.dispatchBatch(limit = 10)
            assertEquals(1, summary.sent)
        }

        assertEquals(HttpMethod.Post, capturedMethod)
        assertEquals(payload, capturedBody)
        assertEquals(eventId.toString(), capturedEventId)
        assertEquals("payment.completed", capturedEventType)
        assertTrue(HmacSigner.verify(capturedBody, secret, capturedSignature))
        assertEquals(OutboxEventStatus.SENT, outbox.findById(eventId)!!.status)
    }

    @Test
    fun ktorWebhookTransportMapsNonSuccessStatusToFailure() {
        val mockEngine = MockEngine {
            respond(content = "bad gateway", status = HttpStatusCode.BadGateway)
        }
        val eventId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        val transport = KtorWebhookTransport(
            targetUrl = "https://webhook.example.test/openpay",
            httpClient = HttpClient(mockEngine),
            ownsClient = true,
        )
        transport.use {
            val event = outbox.findById(eventId)!!
            val result = it.post(event, HmacSigner.sign(event.payload, "secret"))
            assertFalse(result.success)
            assertEquals(502, result.statusCode)
        }
    }

    @Test
    fun outboxWorkerConfigDefaultsDisabledAndValidatesWhenEnabled() {
        val disabled = OutboxWorkerConfig.fromEnv(emptyMap())
        assertFalse(disabled.enabled)

        assertFailsWith<IllegalArgumentException> {
            OutboxWorkerConfig.fromEnv(mapOf("OUTBOX_WORKER_ENABLED" to "true"))
        }
        assertFailsWith<IllegalArgumentException> {
            OutboxWorkerConfig.fromEnv(
                mapOf(
                    "OUTBOX_WORKER_ENABLED" to "true",
                    "WEBHOOK_TARGET_URL" to "https://example.test/hook",
                ),
            )
        }
    }

    @Test
    fun healthEndpointReturns200WhenDbUpAnd503WhenDbDown() = testApplication {
        application {
            module(outboxWorkerConfig = OutboxWorkerConfig(enabled = false))
        }
        val okResponse = client.get("/health")
        assertEquals(HttpStatusCode.OK, okResponse.status)
        val okBody = json.decodeFromString(HealthResponseDto.serializer(), okResponse.bodyAsText())
        assertEquals("ok", okBody.status)
        assertEquals("up", okBody.database)
    }

    @Test
    fun healthEndpointReturns503WhenProbeFails() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                dbHealthCheck = { false },
            )
        }
        val failResponse = client.get("/health")
        assertEquals(HttpStatusCode.ServiceUnavailable, failResponse.status)
        val failBody = json.decodeFromString(HealthResponseDto.serializer(), failResponse.bodyAsText())
        assertEquals("degraded", failBody.status)
        assertEquals("down", failBody.database)
    }

    @Test
    fun healthLiveAndReadyEndpointsMatchKubernetesProbeSemantics() = testApplication {
        var dbUp = true
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                dbHealthCheck = { dbUp },
            )
        }

        val liveUp = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, liveUp.status)
        assertEquals("ok", json.decodeFromString(LivenessResponseDto.serializer(), liveUp.bodyAsText()).status)

        val readyUp = client.get("/health/ready")
        assertEquals(HttpStatusCode.OK, readyUp.status)
        val readyUpBody = json.decodeFromString(HealthResponseDto.serializer(), readyUp.bodyAsText())
        assertEquals("ok", readyUpBody.status)
        assertEquals("up", readyUpBody.database)

        dbUp = false
        val liveWhenDbDown = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, liveWhenDbDown.status)
        assertEquals("ok", json.decodeFromString(LivenessResponseDto.serializer(), liveWhenDbDown.bodyAsText()).status)

        val readyDown = client.get("/health/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, readyDown.status)
        val readyDownBody = json.decodeFromString(HealthResponseDto.serializer(), readyDown.bodyAsText())
        assertEquals("degraded", readyDownBody.status)
        assertEquals("down", readyDownBody.database)
    }

    @Test
    fun accountJournalEndpointReturnsBalancedEntriesAnd404ForMissingAccount() = testApplication {
        payments.pay(
            PaymentRequestDto(accountId.toString(), 2_200L, "Bookstore", "api-journal-1"),
            headerKey = null,
        )
        application {
            module(outboxWorkerConfig = OutboxWorkerConfig(enabled = false))
        }

        val response = client.get("/api/v1/accounts/$accountId/journal")
        assertEquals(HttpStatusCode.OK, response.status)
        val journal = json.decodeFromString(AccountJournalDto.serializer(), response.bodyAsText())
        assertEquals(accountId.toString(), journal.accountId)
        assertEquals(2_200L, journal.debitTotalCents)
        assertEquals(0L, journal.creditTotalCents)
        assertEquals(1, journal.entries.size)
        val entry = journal.entries.single()
        assertEquals(
            entry.lines.filter { it.direction == LedgerDirection.DEBIT }.sumOf { it.amountCents },
            entry.lines.filter { it.direction == LedgerDirection.CREDIT }.sumOf { it.amountCents },
        )

        val missingResponse = client.get("/api/v1/accounts/${UUID.randomUUID()}/journal")
        assertEquals(HttpStatusCode.NotFound, missingResponse.status)
    }
}
