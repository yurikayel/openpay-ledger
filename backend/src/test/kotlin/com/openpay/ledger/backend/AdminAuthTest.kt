package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.security.AdminAuthMode
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminAuthTest {
    private val adminKey = "test-admin-secret-value"
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_admin_auth",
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
                it[ownerName] = "Auth Holder"
                it[email] = "auth-${UUID.randomUUID()}@example.test"
                it[balance] = 1_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun configFromEnvDefaultsFailClosedAndSupportsInsecureDevAndApiKey() {
        assertEquals(AdminAuthMode.FAIL_CLOSED, AdminAuthConfig.fromEnv(emptyMap()).mode)
        assertEquals(
            AdminAuthMode.FAIL_CLOSED,
            AdminAuthConfig.fromEnv(mapOf(AdminAuthConfig.ENV_ADMIN_API_KEY to "   ")).mode,
        )
        assertEquals(
            AdminAuthMode.INSECURE_DEV,
            AdminAuthConfig.fromEnv(mapOf(AdminAuthConfig.ENV_ALLOW_INSECURE_ADMIN to "true")).mode,
        )
        val both = AdminAuthConfig.fromEnv(
            mapOf(
                AdminAuthConfig.ENV_ADMIN_API_KEY to "  my-key  ",
                AdminAuthConfig.ENV_ALLOW_INSECURE_ADMIN to "true",
            ),
        )
        assertEquals(AdminAuthMode.API_KEY, both.mode)
        assertEquals("my-key", both.normalizedApiKey)
    }

    @Test
    fun verifyApiKeyUsesConstantTimeDigestComparisonAndRejectsMismatches() {
        assertTrue(AdminAuth.verifyApiKey("secret-123", "secret-123"))
        assertFalse(AdminAuth.verifyApiKey("secret-123", "secret-124"))
        assertFalse(AdminAuth.verifyApiKey("secret-123", "secret"))
        assertFalse(AdminAuth.verifyApiKey("secret-123", ""))
        assertFalse(AdminAuth.verifyApiKey("", "secret-123"))
    }

    @Test
    fun formatActorSanitizesUnsafeCharactersAndCapsLength() {
        assertEquals("admin:api-key", AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, null))
        assertEquals("admin:api-key", AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, "   "))
        assertEquals("admin:api-key", AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, "!!!"))
        assertEquals(
            "admin:api-key:ops-alice@openpay",
            AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, " ops-alice@openpay "),
        )
        assertEquals(
            "admin:api-key:alicescript",
            AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, "alice\r\n<script>"),
        )
        val longResult = AdminAuth.formatActor(AdminAuth.ACTOR_API_KEY, "x".repeat(200))
        assertEquals(AdminAuth.MAX_ACTOR_LENGTH, longResult.length)
    }

    @Test
    fun adminRoutesFailClosedWith503WhenNoKeyOrInsecureFlagConfigured() = testApplication {
        val dlqId = enqueueDeadLetter()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(),
            )
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/admin/reconcile").status)
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post("/api/v1/admin/outbox/$dlqId/replay").status)
        val patchResp = client.patch("/api/v1/accounts/$accountId/status") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, patchResp.status)
        assertEquals(OutboxEventStatus.DEAD_LETTER, outbox.findById(dlqId)!!.status)
        assertEquals("ACTIVE", accountStatus(accountId))
        assertEquals(0L, auditCount())
    }

    @Test
    fun adminRoutesRejectMissingKeyWith401AndInvalidKeyWith403() = testApplication {
        val dlqId = enqueueDeadLetter()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(apiKey = adminKey),
            )
        }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/reconcile").status)
        val blankKeyResp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "   ")
        }
        assertEquals(HttpStatusCode.Unauthorized, blankKeyResp.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/admin/outbox/$dlqId/replay").status)
        val missingPatch = client.patch("/api/v1/accounts/$accountId/status") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.Unauthorized, missingPatch.status)

        val wrongReconcile = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongReconcile.status)
        val wrongReplay = client.post("/api/v1/admin/outbox/$dlqId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongReplay.status)
        val wrongPatch = client.patch("/api/v1/accounts/$accountId/status") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.Forbidden, wrongPatch.status)

        assertEquals(OutboxEventStatus.DEAD_LETTER, outbox.findById(dlqId)!!.status)
        assertEquals("ACTIVE", accountStatus(accountId))
        assertEquals(0L, auditCount())
    }

    @Test
    fun adminRoutesAllowValidKeyAndRecordActorWhileOperationalRoutesStayAccessible() = testApplication {
        val dlqId = enqueueDeadLetter()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(apiKey = adminKey),
            )
        }

        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        assertEquals(HttpStatusCode.OK, client.get("/metrics").status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/accounts").status)

        val reconcileResp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, reconcileResp.status)

        val replayResp = client.post("/api/v1/admin/outbox/$dlqId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)

        val blockResp = client.patch("/api/v1/accounts/$accountId/status") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header(AdminAuth.HEADER_ADMIN_ACTOR, "risk-ops")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, blockResp.status)
        assertEquals("BLOCKED", accountStatus(accountId))

        val actors = transaction {
            AuditEventsTable.selectAll().associate {
                it[AuditEventsTable.action] to it[AuditEventsTable.actor]
            }
        }
        assertEquals("admin:api-key", actors["OUTBOX_REPLAY"])
        assertEquals("admin:api-key:risk-ops", actors["BLOCK"])
    }

    @Test
    fun insecureDevFlagAllowsRequestsAndMarksAuditActor() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(allowInsecureAdmin = true),
            )
        }

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/reconcile").status)
        val blockResp = client.patch("/api/v1/accounts/$accountId/status") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, blockResp.status)

        val actor = transaction {
            AuditEventsTable.selectAll().single()[AuditEventsTable.actor]
        }
        assertEquals("admin:insecure-dev", actor)
    }

    private fun enqueueDeadLetter(): UUID {
        val id = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        outbox.markDeadLetter(id, "502 Bad Gateway")
        return id
    }

    private fun accountStatus(id: UUID): String = transaction {
        AccountsTable.selectAll().where { AccountsTable.id eq id }.single()[AccountsTable.status]
    }

    private fun auditCount(): Long = transaction { AuditEventsTable.selectAll().count() }
}
