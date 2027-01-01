package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.PaymentRefundedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.ReconciliationReportDto
import com.openpay.ledger.backend.model.RefundRequestDto
import com.openpay.ledger.backend.model.RefundResultDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.RequestId
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundOutcome
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.repo.SystemAccounts
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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
import kotlin.test.assertTrue

class PaymentRefundTest {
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
            "openpay_refund",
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
                it[ownerName] = "Refund Holder"
                it[email] = "refund-${UUID.randomUUID()}@example.test"
                it[balance] = 0L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun refundHappyPathRestoresBalancePostsBalancedEntryEmitsOutboxAuditAndMetrics() = testApplication {
        payments.credit(accountId, 10_000L, "ref-fund-1", "Opening deposit")
        val payResult = payments.pay(
            PaymentRequestDto(accountId.toString(), 3_500L, "Coffee Shop", "ref-pay-1"),
            headerKey = "ref-pay-1",
            requestId = "req-pay-1",
        )
        val paymentId = UUID.fromString(payResult.transactionId)
        assertEquals(6_500L, currentBalance(accountId))
        assertEquals(3_500L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))

        val metrics = LedgerMetrics()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = adminConfig,
            )
        }

        val resp = client.post("/api/v1/payments/$paymentId/refund") {
            contentType(ContentType.Application.Json)
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header(AdminAuth.HEADER_ADMIN_ACTOR, "ops:alice!# ")
            header("Idempotency-Key", "refund-key-1")
            header(RequestId.HEADER_NAME, "req-refund-42")
            setBody(json.encodeToString(RefundRequestDto.serializer(), RefundRequestDto(reason = "Duplicate charge")))
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val dto = json.decodeFromString(RefundResultDto.serializer(), resp.bodyAsText())
        assertEquals(paymentId.toString(), dto.paymentId)
        assertEquals(accountId.toString(), dto.accountId)
        assertEquals(3_500L, dto.amountCents)
        assertEquals(10_000L, dto.newBalanceCents)
        assertEquals("REFUNDED", dto.status)

        assertEquals(10_000L, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))

        val txStatus = transaction {
            TransactionsTable.selectAll().where { TransactionsTable.id eq paymentId }.first()[TransactionsTable.status]
        }
        assertEquals("REFUNDED", txStatus)

        val refundEntryId = UUID.fromString(dto.refundJournalEntryId)
        val entryRow = transaction {
            JournalEntriesTable.selectAll().where { JournalEntriesTable.id eq refundEntryId }.first()
        }
        assertEquals(JournalEntryType.REFUND.name, entryRow[JournalEntriesTable.entryType])
        assertEquals(paymentId, entryRow[JournalEntriesTable.transactionId])
        assertEquals("refund-key-1", entryRow[JournalEntriesTable.idempotencyKey])

        val lines = transaction {
            LedgerLinesTable.selectAll()
                .where { LedgerLinesTable.journalEntryId eq refundEntryId }
                .map { Triple(it[LedgerLinesTable.accountId], it[LedgerLinesTable.direction], it[LedgerLinesTable.amountCents]) }
                .toSet()
        }
        assertEquals(
            setOf(
                Triple(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.DEBIT.name, 3_500L),
                Triple(accountId, LedgerDirection.CREDIT.name, 3_500L),
            ),
            lines,
        )

        val refundEvents = transaction {
            OutboxEventsTable.selectAll()
                .where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }
                .map { it[OutboxEventsTable.aggregateId] to it[OutboxEventsTable.payload] }
        }
        assertEquals(1, refundEvents.size)
        assertEquals(paymentId, refundEvents[0].first)
        val payload = json.decodeFromString(PaymentRefundedPayload.serializer(), refundEvents[0].second)
        assertEquals("req-refund-42", payload.requestId)
        assertEquals("refund-key-1", payload.idempotencyKey)
        assertEquals("Duplicate charge", payload.reason)
        assertEquals(3_500L, payload.amountCents)
        assertEquals(10_000L, payload.newBalanceCents)

        val auditRows = transaction {
            AuditEventsTable.selectAll()
                .where { AuditEventsTable.entityId eq paymentId }
                .map { Triple(it[AuditEventsTable.actor], it[AuditEventsTable.action], it[AuditEventsTable.entityType]) }
        }
        assertEquals(listOf(Triple("admin:api-key:ops:alice", "PAYMENT_REFUNDED", "payment")), auditRows)

        val reconcileResp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, reconcileResp.status)
        val report = json.decodeFromString(ReconciliationReportDto.serializer(), reconcileResp.bodyAsText())
        assertTrue(report.balanced, "Expected balanced reconciliation report: $report")
        assertEquals(report.totalDebitCents, report.totalCreditCents)
        assertEquals(17_000L, report.totalDebitCents)

        val metricsBody = client.get("/metrics").bodyAsText()
        assertMetricValue(metricsBody, """openpay_refunds_total{status="accepted"}""", "1.0")
    }

    @Test
    fun refundEnforcesFailClosedAuthAndInputValidation() = testApplication {
        val paymentId = fundAndPay(5_000L, 1_000L, "auth-pay-1")
        val metrics = LedgerMetrics()

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = AdminAuthConfig(apiKey = null, allowInsecureAdmin = false),
            )
        }

        val failClosed = client.post("/api/v1/payments/$paymentId/refund") {
            header("Idempotency-Key", "fc-key")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, failClosed.status)
    }

    @Test
    fun refundReturns401ForMissingKey403ForInvalidKey404ForUnknownAnd400ForInvalidInput() = testApplication {
        val creditResult = payments.credit(accountId, 5_000L, "val-fund-1", "Deposit")
        val paymentId = UUID.fromString(
            payments.pay(PaymentRequestDto(accountId.toString(), 1_000L, "Shop", "val-pay-1"), null).transactionId,
        )
        val metrics = LedgerMetrics()

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = adminConfig,
            )
        }

        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/payments/$paymentId/refund").status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/v1/payments/$paymentId/refund") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/payments/not-a-uuid/refund") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
                header("Idempotency-Key", "bad-uuid-key")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/payments/$paymentId/refund") {
                contentType(ContentType.Application.Json)
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
                setBody("{malformed-json")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/v1/payments/$paymentId/refund") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.post("/api/v1/payments/${UUID.randomUUID()}/refund") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
                header("Idempotency-Key", "missing-pay-key")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Conflict,
            client.post("/api/v1/payments/${creditResult.transactionId}/refund") {
                header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
                header("Idempotency-Key", "credit-tx-key")
            }.status,
        )

        val metricsBody = client.get("/metrics").bodyAsText()
        assertMetricValue(metricsBody, """openpay_refunds_total{status="invalid"}""", "3.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="not_found"}""", "1.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="conflict"}""", "1.0")
        assertEquals(4_000L, currentBalance(accountId))
    }

    @Test
    fun refundIdempotencyReplayDoesNotDoubleCreditAndDifferentKeyReturns409() = testApplication {
        val paymentId = fundAndPay(8_000L, 2_500L, "idem-pay-1")
        val otherPaymentId = UUID.fromString(
            payments.pay(PaymentRequestDto(accountId.toString(), 500L, "Bakery", "idem-pay-2"), null).transactionId,
        )
        val metrics = LedgerMetrics()

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = adminConfig,
            )
        }

        val firstResp = client.post("/api/v1/payments/$paymentId/refund") {
            contentType(ContentType.Application.Json)
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            setBody(json.encodeToString(RefundRequestDto.serializer(), RefundRequestDto(idempotencyKey = "ref-idem-1")))
        }
        assertEquals(HttpStatusCode.OK, firstResp.status)
        val firstDto = json.decodeFromString(RefundResultDto.serializer(), firstResp.bodyAsText())

        // Replay with same key in header
        val replayResp = client.post("/api/v1/payments/$paymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "ref-idem-1")
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)
        val replayDto = json.decodeFromString(RefundResultDto.serializer(), replayResp.bodyAsText())
        assertEquals(firstDto, replayDto)

        // Different key on same already-refunded payment -> 409
        val conflictSamePay = client.post("/api/v1/payments/$paymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "ref-idem-different")
        }
        assertEquals(HttpStatusCode.Conflict, conflictSamePay.status)

        // Same key reused on a different payment -> 409
        val conflictOtherPay = client.post("/api/v1/payments/$otherPaymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "ref-idem-1")
        }
        assertEquals(HttpStatusCode.Conflict, conflictOtherPay.status)

        assertEquals(7_500L, currentBalance(accountId))
        assertEquals(500L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertEquals(
            1L,
            transaction {
                JournalEntriesTable.selectAll()
                    .where { JournalEntriesTable.entryType eq JournalEntryType.REFUND.name }
                    .count()
            },
        )
        assertEquals(
            1L,
            transaction {
                OutboxEventsTable.selectAll()
                    .where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }
                    .count()
            },
        )
        assertEquals(
            1L,
            transaction {
                AuditEventsTable.selectAll()
                    .where { AuditEventsTable.action eq "PAYMENT_REFUNDED" }
                    .count()
            },
        )

        val metricsBody = client.get("/metrics").bodyAsText()
        assertMetricValue(metricsBody, """openpay_refunds_total{status="accepted"}""", "1.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="idempotent"}""", "1.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="conflict"}""", "2.0")
    }

    @Test
    fun refundIdempotencyKeyWithDifferentReasonReturns409AndIncrementsConflictMetric() = testApplication {
        val paymentId = fundAndPay(8_000L, 2_000L, "ref-reason-pay-1")
        val metrics = LedgerMetrics()
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = adminConfig,
            )
        }

        val key = "ref-reason-idem-1"
        val firstBody = postRefund(paymentId, key, RefundRequestDto(reason = "Duplicate charge"), HttpStatusCode.OK)
        val replayBody = postRefund(paymentId, key, RefundRequestDto(reason = "Duplicate charge"), HttpStatusCode.OK)
        assertEquals(firstBody, replayBody)

        postRefund(paymentId, key, RefundRequestDto(reason = "Fraud"), HttpStatusCode.Conflict)
        postRefund(paymentId, key, null, HttpStatusCode.Conflict)

        assertEquals(8_000L, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertEquals(
            1L,
            transaction {
                JournalEntriesTable.selectAll()
                    .where { JournalEntriesTable.entryType eq JournalEntryType.REFUND.name }
                    .count()
            },
        )
        assertEquals(
            1L,
            transaction {
                OutboxEventsTable.selectAll()
                    .where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }
                    .count()
            },
        )
        assertEquals(
            1L,
            transaction {
                AuditEventsTable.selectAll()
                    .where { AuditEventsTable.action eq "PAYMENT_REFUNDED" }
                    .count()
            },
        )

        val metricsBody = client.get("/metrics").bodyAsText()
        assertMetricValue(metricsBody, """openpay_refunds_total{status="accepted"}""", "1.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="idempotent"}""", "1.0")
        assertMetricValue(metricsBody, """openpay_refunds_total{status="conflict"}""", "2.0")
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.postRefund(
        paymentId: UUID,
        key: String,
        body: RefundRequestDto?,
        expectedStatus: HttpStatusCode,
    ): String {
        val resp = client.post("/api/v1/payments/$paymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", key)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(RefundRequestDto.serializer(), body))
            }
        }
        assertEquals(expectedStatus, resp.status)
        return resp.bodyAsText()
    }

    @Test
    fun concurrentDoubleRefundWithDifferentKeysAllowsExactlyOneAndKeepsReconcileBalanced() {
        val paymentId = fundAndPay(10_000L, 4_000L, "conc-ref-pay-1")
        val refunds = RefundRepository(outbox = outbox, ledger = ledger)

        val outcomes = runConcurrently(2) { idx ->
            refunds.refund(
                paymentId = paymentId,
                headerKey = "conc-refund-diff-$idx",
                request = null,
                actor = "admin:api-key:ops",
                requestId = "req-conc-$idx",
            )
        }

        val successes = outcomes.map { it.getOrThrow() }.filterIsInstance<RefundOutcome.Refunded>()
        val conflicts = outcomes.map { it.getOrThrow() }.filterIsInstance<RefundOutcome.Conflict>()
        assertEquals(1, successes.size, "Expected exactly 1 refund to succeed, got: $outcomes")
        assertEquals(1, conflicts.size, "Expected exactly 1 refund to conflict, got: $outcomes")

        assertEquals(10_000L, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertEquals(
            1L,
            transaction {
                JournalEntriesTable.selectAll()
                    .where { JournalEntriesTable.entryType eq JournalEntryType.REFUND.name }
                    .count()
            },
        )
        assertEquals(
            1L,
            transaction {
                OutboxEventsTable.selectAll()
                    .where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }
                    .count()
            },
        )
        val report = ledger.reconcile()
        assertTrue(report.balanced, "Reconcile must remain balanced after concurrent double refund: $report")
        assertEquals(report.totalDebitCents, report.totalCreditCents)
    }

    @Test
    fun concurrentDoubleRefundWithSameKeyCreditsOnlyOnceAndReturnsSameEntryId() {
        val paymentId = fundAndPay(10_000L, 3_000L, "conc-ref-same-pay")
        val refunds = RefundRepository(outbox = outbox, ledger = ledger)

        val outcomes = runConcurrently(2) { idx ->
            refunds.refund(
                paymentId = paymentId,
                headerKey = "conc-refund-same-key",
                request = null,
                actor = "admin:api-key:ops",
                requestId = "req-same-$idx",
            )
        }

        val successes = outcomes.map { it.getOrThrow() }.filterIsInstance<RefundOutcome.Refunded>()
        assertEquals(2, successes.size, "Expected both same-key calls to return Refunded, got: $outcomes")
        assertEquals(1, successes.map { it.result.refundJournalEntryId }.toSet().size)
        assertEquals(10_000L, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertTrue(ledger.reconcile().balanced)
    }

    @Test
    fun refundSucceedsEvenIfCustomerAccountIsBlocked() {
        val paymentId = fundAndPay(6_000L, 2_000L, "blocked-ref-pay")
        transaction {
            AccountsTable.update({ AccountsTable.id eq accountId }) {
                it[status] = "BLOCKED"
            }
        }
        val outcome = RefundRepository(outbox = outbox, ledger = ledger).refund(
            paymentId = paymentId,
            headerKey = "blocked-ref-key",
            request = null,
            actor = "admin:api-key:risk",
        )
        assertTrue(outcome is RefundOutcome.Refunded)
        assertEquals(6_000L, currentBalance(accountId))
        assertTrue(ledger.reconcile().balanced)
    }

    private fun fundAndPay(fundCents: Long, payCents: Long, payKey: String): UUID {
        payments.credit(accountId, fundCents, "$payKey-fund", "Funding")
        val result = payments.pay(
            PaymentRequestDto(accountId.toString(), payCents, "Merchant", payKey),
            headerKey = payKey,
        )
        return UUID.fromString(result.transactionId)
    }

    private fun currentBalance(id: UUID): Long = transaction {
        AccountsTable.selectAll().where { AccountsTable.id eq id }.first()[AccountsTable.balance]
    }

    private fun <T> runConcurrently(workers: Int, action: (Int) -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(workers)
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until workers).map { idx ->
                pool.submit<Result<T>> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    runCatching { action(idx) }
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
