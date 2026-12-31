package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.IdempotencyConflictException
import com.openpay.ledger.backend.repo.JournalEntryDraft
import com.openpay.ledger.backend.repo.LedgerLineSpec
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundOutcome
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.repo.SystemAccounts
import com.openpay.ledger.backend.repo.UnbalancedJournalException
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.deleteWhere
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DoubleEntryLedgerTest {
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val payments = PaymentRepository(outbox, ledger)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_ledger",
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
                it[ownerName] = "Ledger Holder"
                it[email] = "ledger-${UUID.randomUUID()}@example.test"
                it[balance] = 10_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun paymentAndCreditRecordBalancedDoubleEntryPostings() {
        val payResult = payments.pay(
            PaymentRequestDto(accountId.toString(), 3_000L, "Coffee Shop", "pay-ledger-1"),
            headerKey = null,
        )
        val creditResult = payments.credit(
            accountId = accountId,
            amountCents = 5_000L,
            idempotencyKey = "credit-ledger-1",
            reason = "Manual top-up",
            entryType = JournalEntryType.CREDIT,
        )

        assertEquals(7_000L, payResult.newBalanceCents)
        assertEquals(12_000L, creditResult.newBalanceCents)
        assertEquals(8_000L to 8_000L, ledger.ledgerTotals())

        val journal = ledger.getAccountJournal(accountId)!!
        assertEquals(3_000L, journal.debitTotalCents)
        assertEquals(5_000L, journal.creditTotalCents)
        assertEquals(2, journal.entries.size)
        journal.entries.forEach { entry ->
            val debits = entry.lines.filter { it.direction == LedgerDirection.DEBIT }.sumOf { it.amountCents }
            val credits = entry.lines.filter { it.direction == LedgerDirection.CREDIT }.sumOf { it.amountCents }
            assertEquals(debits, credits)
        }

        val clearingJournal = ledger.getAccountJournal(SystemAccounts.MERCHANT_CLEARING_ID)!!
        assertEquals(0L, clearingJournal.debitTotalCents)
        assertEquals(3_000L, clearingJournal.creditTotalCents)

        val treasuryJournal = ledger.getAccountJournal(SystemAccounts.TREASURY_ID)!!
        assertEquals(5_000L, treasuryJournal.debitTotalCents)
        assertEquals(0L, treasuryJournal.creditTotalCents)
    }

    @Test
    fun creditIdempotencyAndCrossTypeKeyConflict() {
        val first = payments.credit(accountId, 1_000L, "idem-credit-dup", "Bonus")
        val replay = payments.credit(accountId, 1_000L, "idem-credit-dup", "Bonus")
        assertEquals(first.transactionId, replay.transactionId)
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().count() })

        assertFailsWith<IdempotencyConflictException> {
            payments.pay(
                PaymentRequestDto(accountId.toString(), 1_000L, "Shop", "idem-credit-dup"),
                headerKey = null,
            )
        }
        assertEquals(1_000L to 1_000L, ledger.ledgerTotals())
    }

    @Test
    fun unbalancedJournalEntryIsRejectedWithoutPersisting() {
        val unbalanced = JournalEntryDraft(
            transactionId = null,
            idempotencyKey = "unbalanced-1",
            entryType = JournalEntryType.ADJUSTMENT,
            description = "Corrupt entry",
            lines = listOf(
                LedgerLineSpec(accountId, LedgerDirection.DEBIT, 1_000L),
                LedgerLineSpec(accountId, LedgerDirection.CREDIT, 900L),
            ),
        )
        assertFailsWith<UnbalancedJournalException> {
            ledger.recordEntry(unbalanced)
        }
        assertEquals(0L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(0L, transaction { LedgerLinesTable.selectAll().count() })
    }

    @Test
    fun invalidLineCountOrAmountRejected() {
        assertFailsWith<IllegalArgumentException> {
            ledger.validateBalanced(listOf(LedgerLineSpec(accountId, LedgerDirection.DEBIT, 500L)))
        }
        assertFailsWith<IllegalArgumentException> {
            ledger.validateBalanced(
                listOf(
                    LedgerLineSpec(accountId, LedgerDirection.DEBIT, 0L),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, 0L),
                ),
            )
        }
        assertNull(ledger.getAccountJournal(UUID.randomUUID()))
    }

    @Test
    fun concurrentPaymentsAndCreditsPreserveGlobalDoubleEntryInvariant() {
        val workers = 16
        val pool = Executors.newFixedThreadPool(workers)
        val ready = CountDownLatch(workers)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until workers).map { idx ->
                pool.submit<Result<*>> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        if (idx % 2 == 0) {
                            payments.credit(accountId, 500L, "conc-cr-$idx", "Top-up $idx")
                        } else {
                            payments.pay(
                                PaymentRequestDto(accountId.toString(), 400L, "Merchant $idx", "conc-dr-$idx"),
                                headerKey = null,
                            )
                        }
                    }
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            start.countDown()
            val results = futures.map { it.get(15, TimeUnit.SECONDS) }
            assertTrue(results.all { it.isSuccess }, "Unexpected failures: ${results.mapNotNull { it.exceptionOrNull() }}")
        } finally {
            pool.shutdownNow()
        }

        val (debitTotal, creditTotal) = ledger.ledgerTotals()
        assertEquals(debitTotal, creditTotal)
        assertEquals(7_200L, debitTotal) // 8 * 500 + 8 * 400
        assertEquals(16L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(32L, transaction { LedgerLinesTable.selectAll().count() })
    }

    @Test
    fun mixedWorkloadPreservesZeroSumAccountingInvariantUnderConcurrentDuplicates() {
        transaction { AccountsTable.deleteWhere { AccountsTable.id eq accountId } }
        val refunds = RefundRepository(outbox = outbox, ledger = ledger)
        val acctA = insertCustomerAccount("Customer A")
        val acctB = insertCustomerAccount("Customer B")

        payments.credit(acctA, 10_000L, "mix-seed-cr-a", "Seed A")
        payments.credit(acctB, 10_000L, "mix-seed-cr-b", "Seed B")
        val payA1 = payments.pay(PaymentRequestDto(acctA.toString(), 2_000L, "Shop A1", "mix-seed-pay-a1"), null)
        payments.pay(PaymentRequestDto(acctA.toString(), 1_500L, "Shop A2", "mix-seed-pay-a2"), null)
        payments.pay(PaymentRequestDto(acctB.toString(), 1_000L, "Shop B1", "mix-seed-pay-b1"), null)

        val payA1Id = UUID.fromString(payA1.transactionId)
        val tasks = buildMixedWorkloadTasks(refunds, acctA, acctB, payA1Id)
        val results = runConcurrentTasks(tasks)
        assertTrue(results.all { it.isSuccess }, "Unexpected failures: ${results.mapNotNull { it.exceptionOrNull() }}")

        val refundResults = results.mapNotNull { it.getOrNull() as? RefundOutcome }
        assertEquals(4, refundResults.size)
        assertTrue(refundResults.all { it is RefundOutcome.Refunded })
        val refundEntryIds = refundResults.map { (it as RefundOutcome.Refunded).result.refundJournalEntryId }.toSet()
        assertEquals(1, refundEntryIds.size)

        assertZeroSumAccountingInvariant(expectedTotal = 29_000L, expectedEntries = 12L, acctA = acctA, acctB = acctB)
    }

    private fun buildMixedWorkloadTasks(
        refunds: RefundRepository,
        acctA: UUID,
        acctB: UUID,
        payA1Id: UUID,
    ): List<() -> Any> = buildList {
        repeat(4) { add { payments.credit(acctA, 500L, "mix-dup-cr-a", "Dup top-up") } }
        repeat(4) { add { payments.pay(PaymentRequestDto(acctB.toString(), 600L, "Dup Shop B", "mix-dup-pay-b"), null) } }
        repeat(4) { add { refunds.refund(payA1Id, "mix-dup-ref-a1", null, actor = "admin:invariant-test") } }
        repeat(2) { i -> add { payments.credit(acctA, 300L, "mix-fresh-cr-a-$i", "Fresh top-up $i") } }
        repeat(2) { i ->
            add { payments.pay(PaymentRequestDto(acctB.toString(), 400L, "Fresh Shop B", "mix-fresh-pay-b-$i"), null) }
        }
    }

    private fun runConcurrentTasks(tasks: List<() -> Any>): List<Result<Any>> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        try {
            val futures = tasks.map { task ->
                pool.submit<Result<Any>> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    runCatching(task)
                }
            }
            ready.await(5, TimeUnit.SECONDS)
            start.countDown()
            return futures.map { it.get(15, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun assertZeroSumAccountingInvariant(expectedTotal: Long, expectedEntries: Long, acctA: UUID, acctB: UUID) {
        val (debitTotal, creditTotal) = ledger.ledgerTotals()
        assertEquals(debitTotal, creditTotal)
        assertEquals(expectedTotal, debitTotal)
        assertEquals(expectedEntries, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(expectedEntries * 2, transaction { LedgerLinesTable.selectAll().count() })

        val netByAccount = computeNetLedgerBalancesByAccount()
        assertEquals(0L, netByAccount.values.sum(), "Net ledger balance sum across all accounts must be zero")
        assertEquals(9_600L, netByAccount[acctA])
        assertEquals(7_600L, netByAccount[acctB])
        assertEquals(3_900L, netByAccount[SystemAccounts.MERCHANT_CLEARING_ID])
        assertEquals(-21_100L, netByAccount[SystemAccounts.TREASURY_ID])

        val report = ledger.reconcile()
        assertTrue(report.balanced, "Expected balanced reconciliation, got $report")
        assertTrue(report.discrepancies.isEmpty())
        assertEquals(3, report.checkedAccounts) // acctA + acctB + merchant clearing
        assertEquals(expectedTotal, report.totalDebitCents)
        assertEquals(expectedTotal, report.totalCreditCents)
    }

    private fun computeNetLedgerBalancesByAccount(): Map<UUID, Long> = transaction {
        val nets = mutableMapOf<UUID, Long>()
        LedgerLinesTable.selectAll().forEach { row ->
            val id = row[LedgerLinesTable.accountId]
            val signed = when (LedgerDirection.valueOf(row[LedgerLinesTable.direction])) {
                LedgerDirection.CREDIT -> row[LedgerLinesTable.amountCents]
                LedgerDirection.DEBIT -> -row[LedgerLinesTable.amountCents]
            }
            nets[id] = Math.addExact(nets[id] ?: 0L, signed)
        }
        nets
    }

    private fun insertCustomerAccount(name: String): UUID {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now()
        transaction {
            AccountsTable.insert {
                it[AccountsTable.id] = id
                it[ownerName] = name
                it[email] = "acct-$id@example.test"
                it[balance] = 0L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
        return id
    }
}
