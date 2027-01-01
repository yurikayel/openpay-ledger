package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundOutcome
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.repo.SystemAccounts
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaymentRefundConcurrencyTest {
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val payments = PaymentRepository(outbox = outbox, ledger = ledger)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_refund_concurrency",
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
                it[ownerName] = "Concurrent Refund Holder"
                it[email] = "refund-conc-${UUID.randomUUID()}@example.test"
                it[balance] = 0L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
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
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().where { JournalEntriesTable.entryType eq JournalEntryType.REFUND.name }.count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().where { OutboxEventsTable.eventType eq "PAYMENT_REFUNDED" }.count() })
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
}
