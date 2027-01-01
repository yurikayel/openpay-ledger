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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.OffsetDateTime
import java.util.UUID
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
        val paymentId = fundAndPay(10_000L, 3_500L, "ref-pay-1")
        assertEquals(6_500L, currentBalance(accountId))
        assertEquals(3_500L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        configureRefundApp(LedgerMetrics(), adminConfig)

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
        assertRefundResult(dto, paymentId, 3_500L, 10_000L)
        assertRefundJournalAndLines(paymentId, UUID.fromString(dto.refundJournalEntryId), "refund-key-1", 3_500L)
        assertRefundOutboxPayload(paymentId, "refund-key-1", "req-refund-42", "Duplicate charge", 3_500L, 10_000L)
        assertRefundAudit(paymentId, "admin:api-key:ops:alice")
        assertBalancedReconciliation(expectedTotalDebitCents = 17_000L)
        assertMetricValue(client.get("/metrics").bodyAsText(), """openpay_refunds_total{status="accepted"}""", "1.0")
    }

    @Test
    fun refundEnforcesFailClosedAuthWhenNoAdminCredentialsAreConfigured() = testApplication {
        val paymentId = fundAndPay(5_000L, 1_000L, "auth-pay-1")
        configureRefundApp(LedgerMetrics(), AdminAuthConfig(apiKey = null, allowInsecureAdmin = false))
        val failClosed = client.post("/api/v1/payments/$paymentId/refund") {
            header("Idempotency-Key", "fc-key")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, failClosed.status)
    }

    @Test
    fun refundReturns401ForMissingKeyAnd403ForInvalidKey() = testApplication {
        val paymentId = fundAndPay(5_000L, 1_000L, "auth-err-pay-1")
        configureRefundApp(LedgerMetrics(), adminConfig)

        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/v1/payments/$paymentId/refund").status)
        val forbiddenResp = client.post("/api/v1/payments/$paymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)
        assertEquals(4_000L, currentBalance(accountId))
    }

    @Test
    fun refundReturns400ForInvalidPaymentIdMalformedJsonAndMissingIdempotencyKey() = testApplication {
        val paymentId = fundAndPay(5_000L, 1_000L, "val-400-pay-1")
        configureRefundApp(LedgerMetrics(), adminConfig)

        val badUuid = client.post("/api/v1/payments/not-a-uuid/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "bad-uuid-key")
        }
        assertEquals(HttpStatusCode.BadRequest, badUuid.status)

        val badJson = client.post("/api/v1/payments/$paymentId/refund") {
            contentType(ContentType.Application.Json)
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            setBody("{malformed-json")
        }
        assertEquals(HttpStatusCode.BadRequest, badJson.status)

        val missingKey = client.post("/api/v1/payments/$paymentId/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.BadRequest, missingKey.status)

        assertMetricValue(client.get("/metrics").bodyAsText(), """openpay_refunds_total{status="invalid"}""", "3.0")
        assertEquals(4_000L, currentBalance(accountId))
    }

    @Test
    fun refundReturns404ForUnknownPaymentAnd409ForCreditTransaction() = testApplication {
        val creditResult = payments.credit(accountId, 5_000L, "val-404-fund-1", "Deposit")
        payments.pay(PaymentRequestDto(accountId.toString(), 1_000L, "Shop", "val-404-pay-1"), null)
        configureRefundApp(LedgerMetrics(), adminConfig)

        val notFound = client.post("/api/v1/payments/${UUID.randomUUID()}/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "missing-pay-key")
        }
        assertEquals(HttpStatusCode.NotFound, notFound.status)

        val nonRefundable = client.post("/api/v1/payments/${creditResult.transactionId}/refund") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header("Idempotency-Key", "credit-tx-key")
        }
        assertEquals(HttpStatusCode.Conflict, nonRefundable.status)

        val metricsBody = client.get("/metrics").bodyAsText()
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
        configureRefundApp(LedgerMetrics(), adminConfig)

        val firstBody = postRefund(paymentId, "ref-idem-1", RefundRequestDto(idempotencyKey = "ref-idem-1"), HttpStatusCode.OK)
        val replayBody = postRefund(paymentId, "ref-idem-1", null, HttpStatusCode.OK)
        assertEquals(
            json.decodeFromString(RefundResultDto.serializer(), firstBody),
            json.decodeFromString(RefundResultDto.serializer(), replayBody),
        )
        postRefund(paymentId, "ref-idem-different", null, HttpStatusCode.Conflict)
        postRefund(otherPaymentId, "ref-idem-1", null, HttpStatusCode.Conflict)

        assertEquals(7_500L, currentBalance(accountId))
        assertEquals(500L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertSingleRefundRecorded()
        assertRefundMetrics(accepted = "1.0", idempotent = "1.0", conflict = "2.0")
    }

    @Test
    fun refundIdempotencyKeyWithDifferentReasonReturns409AndIncrementsConflictMetric() = testApplication {
        val paymentId = fundAndPay(8_000L, 2_000L, "ref-reason-pay-1")
        configureRefundApp(LedgerMetrics(), adminConfig)

        val key = "ref-reason-idem-1"
        val firstBody = postRefund(paymentId, key, RefundRequestDto(reason = "Duplicate charge"), HttpStatusCode.OK)
        val replayBody = postRefund(paymentId, key, RefundRequestDto(reason = "Duplicate charge"), HttpStatusCode.OK)
        assertEquals(firstBody, replayBody)
        postRefund(paymentId, key, RefundRequestDto(reason = "Fraud"), HttpStatusCode.Conflict)
        postRefund(paymentId, key, null, HttpStatusCode.Conflict)

        assertEquals(8_000L, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        assertSingleRefundRecorded()
        assertRefundMetrics(accepted = "1.0", idempotent = "1.0", conflict = "2.0")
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

    private fun ApplicationTestBuilder.configureRefundApp(metrics: LedgerMetrics, authConfig: AdminAuthConfig) {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                adminAuthConfig = authConfig,
            )
        }
    }

    private suspend fun ApplicationTestBuilder.postRefund(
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

    private fun assertRefundResult(dto: RefundResultDto, paymentId: UUID, amount: Long, newBalance: Long) {
        assertEquals(paymentId.toString(), dto.paymentId)
        assertEquals(accountId.toString(), dto.accountId)
        assertEquals(amount, dto.amountCents)
        assertEquals(newBalance, dto.newBalanceCents)
        assertEquals("REFUNDED", dto.status)
        assertEquals(newBalance, currentBalance(accountId))
        assertEquals(0L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
        val txStatus = transaction {
            TransactionsTable.selectAll().where { TransactionsTable.id eq paymentId }.first()[TransactionsTable.status]
        }
        assertEquals("REFUNDED", txStatus)
    }

    private fun assertRefundJournalAndLines(paymentId: UUID, entryId: UUID, key: String, amount: Long) {
        val entryRow = transaction {
            JournalEntriesTable.selectAll().where { JournalEntriesTable.id eq entryId }.first()
        }
        assertEquals(JournalEntryType.REFUND.name, entryRow[JournalEntriesTable.entryType])
        assertEquals(paymentId, entryRow[JournalEntriesTable.transactionId])
        assertEquals(key, entryRow[JournalEntriesTable.idempotencyKey])
        val lines = transaction {
            LedgerLinesTable.selectAll()
                .where { LedgerLinesTable.journalEntryId eq entryId }
                .map { Triple(it[LedgerLinesTable.accountId], it[LedgerLinesTable.direction], it[LedgerLinesTable.amountCents]) }
                .toSet()
        }
        assertEquals(
            setOf(
                Triple(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.DEBIT.name, amount),
                Triple(accountId, LedgerDirection.CREDIT.name, amount),
            ),
            lines,
        )
    }

    private fun assertRefundOutboxPayload(
        paymentId: UUID,
        key: String,
        requestId: String,
        reason: String,
        amount: Long,
        newBalance: Long,
    ) {
        val refundEvents = transaction {
            OutboxEventsTable.selectAll()
                .where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }
                .map { it[OutboxEventsTable.aggregateId] to it[OutboxEventsTable.payload] }
        }
        assertEquals(1, refundEvents.size)
        assertEquals(paymentId, refundEvents[0].first)
        val payload = json.decodeFromString(PaymentRefundedPayload.serializer(), refundEvents[0].second)
        assertEquals(requestId, payload.requestId)
        assertEquals(key, payload.idempotencyKey)
        assertEquals(reason, payload.reason)
        assertEquals(amount, payload.amountCents)
        assertEquals(newBalance, payload.newBalanceCents)
    }

    private fun assertRefundAudit(paymentId: UUID, expectedActor: String) {
        val auditRows = transaction {
            AuditEventsTable.selectAll()
                .where { AuditEventsTable.entityId eq paymentId }
                .map { Triple(it[AuditEventsTable.actor], it[AuditEventsTable.action], it[AuditEventsTable.entityType]) }
        }
        assertEquals(listOf(Triple(expectedActor, "PAYMENT_REFUNDED", "payment")), auditRows)
    }

    private suspend fun ApplicationTestBuilder.assertBalancedReconciliation(expectedTotalDebitCents: Long) {
        val reconcileResp = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
        }
        assertEquals(HttpStatusCode.OK, reconcileResp.status)
        val report = json.decodeFromString(ReconciliationReportDto.serializer(), reconcileResp.bodyAsText())
        assertTrue(report.balanced, "Expected balanced reconciliation report: $report")
        assertEquals(report.totalDebitCents, report.totalCreditCents)
        assertEquals(expectedTotalDebitCents, report.totalDebitCents)
    }

    private fun assertSingleRefundRecorded() {
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().where { JournalEntriesTable.entryType eq JournalEntryType.REFUND.name }.count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }.count() })
        assertEquals(1L, transaction { AuditEventsTable.selectAll().where { AuditEventsTable.action eq "PAYMENT_REFUNDED" }.count() })
    }

    private suspend fun ApplicationTestBuilder.assertRefundMetrics(accepted: String, idempotent: String, conflict: String) {
        val body = client.get("/metrics").bodyAsText()
        assertMetricValue(body, """openpay_refunds_total{status="accepted"}""", accepted)
        assertMetricValue(body, """openpay_refunds_total{status="idempotent"}""", idempotent)
        assertMetricValue(body, """openpay_refunds_total{status="conflict"}""", conflict)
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

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
