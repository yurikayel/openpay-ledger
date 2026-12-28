package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.OutboxEventDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.ReconciliationReportDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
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
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminEndpointsTest {
    private val adminKey = "test-admin-key-not-secret"
    private val adminConfig = AdminAuthConfig(apiKey = adminKey)
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val payments = PaymentRepository(outbox = outbox, ledger = ledger)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_admin",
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
                it[ownerName] = "Reconcile Holder"
                it[email] = "reconcile-${UUID.randomUUID()}@example.test"
                it[balance] = 0L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun reconcileReturnsBalancedAfterCreditsPaymentsAndConcurrentRaces() = testApplication {
        payments.credit(accountId, 10_000L, "rec-init-credit", "Opening funding")
        payments.pay(PaymentRequestDto(accountId.toString(), 1_500L, "Cafe", "rec-init-pay"), headerKey = null)
        runConcurrentCreditsAndPayments()

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = LedgerMetrics(),
                adminAuthConfig = adminConfig,
            )
        }

        val resp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val report = json.decodeFromString(ReconciliationReportDto.serializer(), resp.bodyAsText())
        assertTrue(report.balanced, "Expected balanced report, got: $report")
        assertEquals(2, report.checkedAccounts) // customer + merchant clearing (treasury verified via global totals)
        assertTrue(report.discrepancies.isEmpty())
        assertEquals(report.totalDebitCents, report.totalCreditCents)
        assertEquals(18_700L, report.totalDebitCents) // (10_000 + 6*500) + (1_500 + 6*700)
    }

    @Test
    fun reconcileDetectsTamperedCachedBalance() = testApplication {
        payments.credit(accountId, 5_000L, "rec-tamper-cr", "Funding")
        payments.pay(PaymentRequestDto(accountId.toString(), 1_200L, "Shop", "rec-tamper-pay"), headerKey = null)
        transaction {
            AccountsTable.update({ AccountsTable.id eq accountId }) {
                it[balance] = 9_999L
            }
        }

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val resp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val report = json.decodeFromString(ReconciliationReportDto.serializer(), resp.bodyAsText())
        assertFalse(report.balanced)
        assertEquals(1, report.discrepancies.size)
        val d = report.discrepancies.single()
        assertEquals(accountId.toString(), d.accountId)
        assertEquals(9_999L, d.cachedBalanceCents)
        assertEquals(3_800L, d.ledgerBalanceCents)
        assertEquals(6_199L, d.deltaCents)
    }

    @Test
    fun outboxReplayTransitionsDeadLetterToPendingRecordsAuditAndIncrementsMetric() = testApplication {
        val dlqId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        outbox.markDeadLetter(dlqId, "502 Bad Gateway")
        val metrics = LedgerMetrics(
            outboxPendingProvider = { outbox.countByStatus(listOf(OutboxEventStatus.PENDING, OutboxEventStatus.FAILED)) },
            outboxDlqProvider = { outbox.countByStatus(listOf(OutboxEventStatus.DEAD_LETTER)) },
        )

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = adminConfig,
            )
        }

        val resp = client.post("/api/v1/admin/outbox/$dlqId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header(AdminAuth.HEADER_ADMIN_ACTOR, "ops-lead")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val dto = json.decodeFromString(OutboxEventDto.serializer(), resp.bodyAsText())
        assertEquals(dlqId.toString(), dto.id)
        assertEquals(OutboxEventStatus.PENDING, dto.status)
        assertEquals(0, dto.attempts)
        assertNull(dto.lastError)
        assertEquals(1, outbox.fetchPending(limit = 10).count { it.id == dlqId.toString() })

        val auditRows = transaction {
            AuditEventsTable.selectAll()
                .where { AuditEventsTable.entityId eq dlqId }
                .map { Triple(it[AuditEventsTable.actor], it[AuditEventsTable.action], it[AuditEventsTable.entityType]) }
        }
        assertEquals(listOf(Triple("admin:api-key:ops-lead", "OUTBOX_REPLAY", "outbox_event")), auditRows)

        val metricsBody = client.get("/metrics").bodyAsText()
        assertMetricValue(metricsBody, "openpay_outbox_replayed_total", "1.0")
        assertMetricValue(metricsBody, "openpay_outbox_pending", "1.0")
        assertMetricValue(metricsBody, "openpay_outbox_dlq", "0.0")
    }

    @Test
    fun outboxReplayReturns404ForUnknownIdAnd409ForNonDeadLetter() = testApplication {
        val pendingId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        val sentId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}"))
        outbox.markSent(sentId)

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = adminConfig,
            )
        }

        val missingResp = client.post("/api/v1/admin/outbox/${UUID.randomUUID()}/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.NotFound, missingResp.status)

        val pendingResp = client.post("/api/v1/admin/outbox/$pendingId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.Conflict, pendingResp.status)

        val sentResp = client.post("/api/v1/admin/outbox/$sentId/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.Conflict, sentResp.status)

        val invalidResp = client.post("/api/v1/admin/outbox/not-a-uuid/replay") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.BadRequest, invalidResp.status)

        assertEquals(0L, transaction { AuditEventsTable.selectAll().count() })
    }

    private fun runConcurrentCreditsAndPayments() {
        val workers = 12
        val pool = Executors.newFixedThreadPool(workers)
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until workers).map { idx ->
                pool.submit<Result<*>> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    runCatching { executeConcurrentOp(idx) }
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            start.countDown()
            val results = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertTrue(results.all { it.isSuccess }, "Unexpected failures: ${results.mapNotNull { it.exceptionOrNull() }}")
        } finally {
            pool.shutdownNow()
        }
    }

    private fun executeConcurrentOp(idx: Int) {
        if (idx % 2 == 0) {
            payments.credit(accountId, 500L, "rec-conc-cr-$idx", "Top-up $idx")
        } else {
            payments.pay(PaymentRequestDto(accountId.toString(), 700L, "Merchant $idx", "rec-conc-dr-$idx"), headerKey = null)
        }
    }

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
