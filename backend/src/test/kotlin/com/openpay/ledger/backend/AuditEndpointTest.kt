package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.model.AuditEventDto
import com.openpay.ledger.backend.repo.AuditRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuditEndpointTest {
    private val adminKey = "test-admin-audit-key"
    private val adminConfig = AdminAuthConfig(apiKey = adminKey)
    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(AuditEventDto.serializer())

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset("openpay_admin_audit", AuditEventsTable)
    }

    @Test
    fun listAuditEnforcesFailClosed503WhenUnconfigured() = testApplication {
        insertAuditEvent(actor = "admin:api-key:ops", action = "BLOCK")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = AdminAuthConfig(),
            )
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/audit").status)
    }

    @Test
    fun listAuditRejectsMissingBlankAndWrongApiKey() = testApplication {
        insertAuditEvent(actor = "admin:api-key:ops", action = "BLOCK")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = adminConfig,
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/audit").status)
        val blankResp = client.get("/api/v1/audit") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "   ")
        }
        assertEquals(HttpStatusCode.Unauthorized, blankResp.status)
        val wrongResp = client.get("/api/v1/audit") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongResp.status)
    }

    @Test
    fun listAuditAllowsInsecureDevModeWhenExplicitlyEnabled() = testApplication {
        val id = insertAuditEvent(actor = "admin:insecure-dev", action = "UNBLOCK")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = AdminAuthConfig(allowInsecureAdmin = true),
            )
        }
        val resp = client.get("/api/v1/audit")
        assertEquals(HttpStatusCode.OK, resp.status)
        val events = json.decodeFromString(listSerializer, resp.bodyAsText())
        assertEquals(listOf(id.toString()), events.map { it.id })
    }

    @Test
    fun listAuditOrdersDeterministicallyAndAppliesDefaultLimit() = testApplication {
        val base = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.UTC)
        val tieA = insertAuditEvent(createdAt = base.plusHours(2), actor = "admin:api-key:a", action = "BLOCK")
        val tieB = insertAuditEvent(createdAt = base.plusHours(2), actor = "admin:api-key:b", action = "UNBLOCK")
        val olderIds = (0 until 55).map { idx ->
            insertAuditEvent(
                createdAt = base.plusSeconds(idx.toLong()),
                actor = "admin:api-key:ops",
                action = "OUTBOX_REPLAY",
            )
        }

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = adminConfig,
            )
        }

        val resp = client.get("/api/v1/audit") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val events = json.decodeFromString(listSerializer, resp.bodyAsText())
        assertEquals(AuditRepository.DEFAULT_LIST_LIMIT, events.size)

        val expectedTieOrder = listOf(tieA.toString(), tieB.toString()).sortedDescending()
        assertEquals(expectedTieOrder, events.take(2).map { it.id })
        assertEquals(olderIds.last().toString(), events[2].id)
    }

    @Test
    fun listAuditFiltersByActorAndActionAndRespectsLimit() = testApplication {
        val base = OffsetDateTime.of(2026, 6, 2, 12, 0, 0, 0, ZoneOffset.UTC)
        val aliceBlockOld = insertAuditEvent(base, "admin:api-key:alice", "BLOCK")
        val aliceReplay = insertAuditEvent(base.plusSeconds(1), "admin:api-key:alice", "OUTBOX_REPLAY")
        val bobBlock = insertAuditEvent(base.plusSeconds(2), "admin:api-key:bob", "BLOCK")
        val aliceBlockNew = insertAuditEvent(base.plusSeconds(3), "admin:api-key:alice", "BLOCK")

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = adminConfig,
            )
        }

        val byActor = getAudit("/api/v1/audit?actor=admin:api-key:alice")
        assertEquals(
            listOf(aliceBlockNew, aliceReplay, aliceBlockOld).map { it.toString() },
            byActor.map { it.id },
        )

        val byAction = getAudit("/api/v1/audit?action=BLOCK")
        assertEquals(
            listOf(aliceBlockNew, bobBlock, aliceBlockOld).map { it.toString() },
            byAction.map { it.id },
        )

        val combined = getAudit("/api/v1/audit?actor=admin:api-key:alice&action=BLOCK&limit=1")
        assertEquals(listOf(aliceBlockNew.toString()), combined.map { it.id })

        val empty = getAudit("/api/v1/audit?actor=admin:api-key:nobody&action=BLOCK")
        assertTrue(empty.isEmpty())
    }

    @Test
    fun listAuditRejectsInvalidDuplicateAndInjectionQueryParams() = testApplication {
        insertAuditEvent(actor = "admin:api-key:alice", action = "BLOCK")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                adminAuthConfig = adminConfig,
            )
        }

        val tooLong = "a".repeat(AuditRepository.MAX_FILTER_LENGTH + 1)
        listOf(
            "/api/v1/audit?limit=0",
            "/api/v1/audit?limit=-1",
            "/api/v1/audit?limit=201",
            "/api/v1/audit?limit=abc",
            "/api/v1/audit?limit=",
            "/api/v1/audit?limit=1&limit=2",
            "/api/v1/audit?actor=",
            "/api/v1/audit?actor=%20%20",
            "/api/v1/audit?actor=a&actor=b",
            "/api/v1/audit?actor=$tooLong",
            "/api/v1/audit?actor=alice%27%20OR%201=1--",
            "/api/v1/audit?action=",
            "/api/v1/audit?action=%20",
            "/api/v1/audit?action=BLOCK&action=UNBLOCK",
            "/api/v1/audit?action=$tooLong",
            "/api/v1/audit?action=BLOCK;DROP",
            "/api/v1/audit?action=BLOCK%20OR%201=1",
        ).forEach { path ->
            val resp = client.get(path) { header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey) }
            assertEquals(HttpStatusCode.BadRequest, resp.status, "Expected 400 for $path")
        }
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.getAudit(path: String): List<AuditEventDto> {
        val resp = client.get(path) { header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey) }
        assertEquals(HttpStatusCode.OK, resp.status, "Expected 200 for $path")
        return json.decodeFromString(listSerializer, resp.bodyAsText())
    }

    private fun insertAuditEvent(
        createdAt: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
        actor: String,
        action: String,
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            AuditEventsTable.insert {
                it[AuditEventsTable.id] = id
                it[AuditEventsTable.actor] = actor
                it[AuditEventsTable.action] = action
                it[AuditEventsTable.entityType] = "account"
                it[AuditEventsTable.entityId] = UUID.randomUUID()
                it[AuditEventsTable.createdAt] = createdAt
            }
        }
        return id
    }
}
