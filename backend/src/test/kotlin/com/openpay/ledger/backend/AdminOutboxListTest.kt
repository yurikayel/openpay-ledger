package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.model.OutboxEventListDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminOutboxListTest {
    private val adminKey = "test-admin-outbox-key"
    private val adminConfig = AdminAuthConfig(apiKey = adminKey)
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset("openpay_admin_outbox", AuditEventsTable, OutboxEventsTable)
    }

    @Test
    fun listOutboxEnforcesFailClosed503MissingKey401AndInvalidKey403() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(),
            )
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/admin/outbox").status)
    }

    @Test
    fun listOutboxRejectsMissingBlankAndWrongApiKey() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/outbox").status)
        val blankResp = client.get("/api/v1/admin/outbox") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "   ")
        }
        assertEquals(HttpStatusCode.Unauthorized, blankResp.status)
        val wrongResp = client.get("/api/v1/admin/outbox") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongResp.status)
    }

    @Test
    fun listOutboxOrdersDeterministicallyFiltersByStatusAndOmitsPayload() = testApplication {
        val base = OffsetDateTime.of(2026, 5, 1, 10, 0, 0, 0, ZoneOffset.UTC)
        val oldestId = outbox.enqueue(draft("secret-payload-oldest"), now = base)
        val sameTimeA = outbox.enqueue(draft("secret-payload-a"), now = base.plusMinutes(5))
        val sameTimeB = outbox.enqueue(draft("secret-payload-b"), now = base.plusMinutes(5))
        val newestDlqId = outbox.enqueue(draft("secret-payload-newest"), now = base.plusMinutes(10))

        outbox.markSent(oldestId, now = base.plusMinutes(1))
        outbox.markFailed(sameTimeA, "503 Service Unavailable", base.plusMinutes(6), now = base.plusMinutes(5))
        outbox.markDeadLetter(newestDlqId, "502\nBad Gateway " + "x".repeat(600), now = base.plusMinutes(11))

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val allResp = client.get("/api/v1/admin/outbox") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, allResp.status)
        val rawBody = allResp.bodyAsText()
        assertFalse(rawBody.contains("secret-payload"), "List response must not expose raw event payload")
        assertFalse(rawBody.contains("\"payload\""), "List DTO must omit payload field")

        val allList = json.decodeFromString(OutboxEventListDto.serializer(), rawBody)
        assertNull(allList.statusFilter)
        assertEquals(OutboxRepository.DEFAULT_LIST_LIMIT, allList.limit)
        val expectedMiddle = listOf(sameTimeA.toString(), sameTimeB.toString()).sortedDescending()
        assertEquals(listOf(newestDlqId.toString()) + expectedMiddle + listOf(oldestId.toString()), allList.events.map { it.id })

        val dlqItem = allList.events.first()
        assertEquals(OutboxEventStatus.DEAD_LETTER, dlqItem.status)
        assertEquals(1, dlqItem.attempts)
        assertNotNull(dlqItem.lastError)
        assertFalse(dlqItem.lastError!!.contains('\n'))
        assertEquals(OutboxRepository.MAX_LAST_ERROR_LENGTH + 3, dlqItem.lastError!!.length)
        assertTrue(dlqItem.lastError!!.endsWith("..."))

        val dlqResp = client.get("/api/v1/admin/outbox?status=DEAD_LETTER") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, dlqResp.status)
        val dlqList = json.decodeFromString(OutboxEventListDto.serializer(), dlqResp.bodyAsText())
        assertEquals(OutboxEventStatus.DEAD_LETTER, dlqList.statusFilter)
        assertEquals(listOf(newestDlqId.toString()), dlqList.events.map { it.id })
    }

    @Test
    fun listOutboxValidatesStatusAllowlistAndLimitBounds() = testApplication {
        val base = OffsetDateTime.of(2026, 5, 1, 12, 0, 0, 0, ZoneOffset.UTC)
        repeat(3) { idx -> outbox.enqueue(draft("{}"), now = base.plusSeconds(idx.toLong())) }

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val limitedResp = client.get("/api/v1/admin/outbox?limit=2") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, limitedResp.status)
        val limitedList = json.decodeFromString(OutboxEventListDto.serializer(), limitedResp.bodyAsText())
        assertEquals(2, limitedList.limit)
        assertEquals(2, limitedList.events.size)

        listOf(
            "/api/v1/admin/outbox?status=RETRYING",
            "/api/v1/admin/outbox?status=PUBLISHED",
            "/api/v1/admin/outbox?status=dead_letter",
            "/api/v1/admin/outbox?status=",
            "/api/v1/admin/outbox?status=PENDING&status=FAILED",
            "/api/v1/admin/outbox?limit=0",
            "/api/v1/admin/outbox?limit=-5",
            "/api/v1/admin/outbox?limit=201",
            "/api/v1/admin/outbox?limit=abc",
            "/api/v1/admin/outbox?limit=1&limit=2",
            "/api/v1/admin/outbox?offset=-1",
            "/api/v1/admin/outbox?offset=abc",
            "/api/v1/admin/outbox?offset=",
            "/api/v1/admin/outbox?offset=0&offset=1",
        ).forEach { path ->
            val badResp = client.get(path) { header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey) }
            assertEquals(HttpStatusCode.BadRequest, badResp.status, "Expected 400 for $path")
        }

        val minResp = getOutbox("/api/v1/admin/outbox?limit=1&offset=0")
        assertEquals(1, minResp.limit)
        assertEquals(1, minResp.events.size)

        val maxResp = getOutbox("/api/v1/admin/outbox?limit=200&offset=0")
        assertEquals(OutboxRepository.MAX_LIST_LIMIT, maxResp.limit)
        assertEquals(3, maxResp.events.size)
    }

    @Test
    fun listOutboxSupportsLimitAndOffsetSlicingWithDeterministicOrderingAndStatusFilter() = testApplication {
        val base = OffsetDateTime.of(2026, 5, 1, 14, 0, 0, 0, ZoneOffset.UTC)
        val oldestId = outbox.enqueue(draft("{}"), now = base)
        val tieA = outbox.enqueue(draft("{}"), now = base.plusSeconds(10))
        val tieB = outbox.enqueue(draft("{}"), now = base.plusSeconds(10))
        val midId = outbox.enqueue(draft("{}"), now = base.plusSeconds(20))
        val newestId = outbox.enqueue(draft("{}"), now = base.plusSeconds(30))
        val sentId = outbox.enqueue(draft("{}"), now = base.plusSeconds(40))
        outbox.markSent(sentId, now = base.plusSeconds(41))

        val expectedPending = listOf(newestId, midId)
            .map { it.toString() } +
            listOf(tieA.toString(), tieB.toString()).sortedDescending() +
            listOf(oldestId.toString())

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val page0 = getOutbox("/api/v1/admin/outbox?status=PENDING&limit=2&offset=0")
        val page1 = getOutbox("/api/v1/admin/outbox?status=PENDING&limit=2&offset=2")
        val page2 = getOutbox("/api/v1/admin/outbox?status=PENDING&limit=2&offset=4")
        val pastEnd = getOutbox("/api/v1/admin/outbox?status=PENDING&limit=2&offset=10")

        assertEquals(expectedPending.subList(0, 2), page0.events.map { it.id })
        assertEquals(expectedPending.subList(2, 4), page1.events.map { it.id })
        assertEquals(expectedPending.subList(4, 5), page2.events.map { it.id })
        assertTrue(pastEnd.events.isEmpty())
    }

    @Test
    fun replayRemovesEventFromDeadLetterListingAndMovesItToPending() = testApplication {
        val dlqId = outbox.enqueue(draft("{}"))
        outbox.markDeadLetter(dlqId, "500 Internal Server Error")

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val beforeDlq = getOutbox("/api/v1/admin/outbox?status=DEAD_LETTER")
        assertEquals(listOf(dlqId.toString()), beforeDlq.events.map { it.id })

        val replayResp = client.post("/api/v1/admin/outbox/$dlqId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)

        val afterDlq = getOutbox("/api/v1/admin/outbox?status=DEAD_LETTER")
        assertTrue(afterDlq.events.isEmpty())

        val pending = getOutbox("/api/v1/admin/outbox?status=PENDING")
        assertEquals(listOf(dlqId.toString()), pending.events.map { it.id })
        assertEquals(0, pending.events.single().attempts)
        assertNull(pending.events.single().lastError)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.getOutbox(path: String): OutboxEventListDto {
        val resp = client.get(path) { header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey) }
        assertEquals(HttpStatusCode.OK, resp.status)
        return json.decodeFromString(OutboxEventListDto.serializer(), resp.bodyAsText())
    }

    private fun draft(payload: String): OutboxDraft = OutboxDraft(
        aggregateType = "payment",
        aggregateId = UUID.randomUUID(),
        eventType = "payment.completed",
        payload = payload,
    )
}
