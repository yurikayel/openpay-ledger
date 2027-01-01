package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.IdempotencyConflictException
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PaymentConcurrencyAndValidationTest {
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val payments = PaymentRepository(outbox, ledger)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_conc",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        transaction {
            accountId = insertAccount(balanceCents = 10_000L)
        }
    }

    private fun insertAccount(balanceCents: Long, status: String = "ACTIVE"): UUID {
        val id = UUID.randomUUID()
        AccountsTable.insert {
            it[AccountsTable.id] = id
            it[ownerName] = "Holder"
            it[email] = "holder-${UUID.randomUUID()}@example.test"
            it[balance] = balanceCents
            it[currency] = "BRL"
            it[AccountsTable.status] = status
            it[createdAt] = OffsetDateTime.now()
            it[updatedAt] = OffsetDateTime.now()
        }
        return id
    }

    private fun currentBalance(id: UUID): Long = transaction {
        AccountsTable.selectAll().where { AccountsTable.id eq id }.first()[AccountsTable.balance]
    }

    @Test
    fun concurrentDebitsPreventLostUpdatesAndNegativeBalance() {
        val workers = 20
        val amountPerDebit = 1_500L // 10_000 / 1_500 = 6 successful debits, 1_000 remaining
        val results = runConcurrently(workers) { idx ->
            payments.pay(
                PaymentRequestDto(accountId.toString(), amountPerDebit, "Merchant", "conc-$idx"),
                headerKey = null,
            )
        }

        val successes = results.filter { it.isSuccess }
        val failures = results.filter { it.isFailure }

        assertEquals(6, successes.size, "Expected exactly 6 debits to succeed")
        assertEquals(14, failures.size, "Expected exactly 14 debits to fail")
        assertTrue(
            failures.all { it.exceptionOrNull() is IllegalArgumentException && it.exceptionOrNull()?.message == "Insufficient funds" },
            "Unexpected failure type: ${failures.map { it.exceptionOrNull() }}",
        )
        assertEquals(1_000L, currentBalance(accountId))
        assertEquals(6L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(6L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(6L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(12L, transaction { LedgerLinesTable.selectAll().count() })
        assertEquals(9_000L to 9_000L, ledger.ledgerTotals())
        assertEquals(9_000L, currentBalance(SystemAccounts.MERCHANT_CLEARING_ID))
    }

    @Test
    fun concurrentDuplicateIdempotencyKeyDebitsOnlyOnce() {
        val workers = 10
        val key = "idem-race-same"
        val results = runConcurrently(workers) {
            payments.pay(
                PaymentRequestDto(accountId.toString(), 2_000L, "Merchant", key),
                headerKey = key,
            )
        }

        assertTrue(results.all { it.isSuccess }, "Expected zero errors: ${results.mapNotNull { it.exceptionOrNull() }}")
        val txIds = results.map { it.getOrThrow().transactionId }.toSet()
        assertEquals(1, txIds.size, "All concurrent duplicates must return the same transactionId")
        assertEquals(8_000L, currentBalance(accountId))
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(2_000L to 2_000L, ledger.ledgerTotals())
    }

    @Test
    fun concurrentDuplicateIdempotencyKeyExhaustingBalanceReturnsWinnerIdempotently() {
        val exactAccount = transaction { insertAccount(balanceCents = 2_000L) }
        val workers = 8
        val key = "idem-race-exact"
        val results = runConcurrently(workers) {
            payments.pay(
                PaymentRequestDto(exactAccount.toString(), 2_000L, "Merchant", key),
                headerKey = key,
            )
        }

        assertTrue(results.all { it.isSuccess }, "Expected zero errors: ${results.mapNotNull { it.exceptionOrNull() }}")
        assertEquals(1, results.map { it.getOrThrow().transactionId }.toSet().size)
        assertEquals(0L, currentBalance(exactAccount))
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
    }

    @Test
    fun idempotencyKeyWithDifferentAmountThrowsConflict() {
        val key = "idem-amount-conflict"
        payments.pay(PaymentRequestDto(accountId.toString(), 1_000L, "Merchant", key), headerKey = null)

        assertFailsWith<IdempotencyConflictException> {
            payments.pay(PaymentRequestDto(accountId.toString(), 2_000L, "Merchant", key), headerKey = key)
        }
        assertEquals(9_000L, currentBalance(accountId))
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
    }

    @Test
    fun idempotencyKeyWithDifferentAccountThrowsConflict() {
        val otherAccount = transaction { insertAccount(balanceCents = 10_000L) }
        val key = "idem-account-conflict"
        payments.pay(PaymentRequestDto(accountId.toString(), 1_000L, "Merchant", key), headerKey = null)

        assertFailsWith<IdempotencyConflictException> {
            payments.pay(PaymentRequestDto(otherAccount.toString(), 1_000L, "Merchant", key), headerKey = key)
        }
        assertEquals(9_000L, currentBalance(accountId))
        assertEquals(10_000L, currentBalance(otherAccount))
    }

    @Test
    fun idempotencyKeyWithDifferentCounterpartyThrowsConflict() {
        val key = "idem-counterparty-conflict"
        val first = payments.pay(
            PaymentRequestDto(accountId.toString(), 1_000L, "Coffee Shop", key),
            headerKey = key,
        )
        val replay = payments.pay(
            PaymentRequestDto(accountId.toString(), 1_000L, "Coffee Shop", key),
            headerKey = key,
        )
        assertEquals(first.transactionId, replay.transactionId)

        assertFailsWith<IdempotencyConflictException> {
            payments.pay(
                PaymentRequestDto(accountId.toString(), 1_000L, "Casino", key),
                headerKey = key,
            )
        }
        assertEquals(9_000L, currentBalance(accountId))
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().count() })
    }

    @Test
    fun concurrentIdempotencyKeyWithDifferentCounterpartyAllowsWinnerAndRejectsConflict() {
        val key = "idem-race-counterparty-mismatch"
        val results = runConcurrently(8) { idx ->
            payments.pay(
                PaymentRequestDto(accountId.toString(), 1_500L, "Merchant-$idx", key),
                headerKey = key,
            )
        }

        val successes = results.filter { it.isSuccess }
        val failures = results.filter { it.isFailure }
        assertEquals(1, successes.size, "Expected exactly 1 winner, got: $results")
        assertEquals(7, failures.size)
        assertTrue(
            failures.all { it.exceptionOrNull() is IdempotencyConflictException },
            "Expected IdempotencyConflictException for mismatched payloads, got: ${failures.map { it.exceptionOrNull() }}",
        )
        assertEquals(8_500L, currentBalance(accountId))
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(1L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(1_500L to 1_500L, ledger.ledgerTotals())
    }

    @Test
    fun nonPositiveAmountIsRejectedBeforeDebit() {
        assertFailsWith<IllegalArgumentException> {
            payments.pay(PaymentRequestDto(accountId.toString(), 0L, "Merchant", "idem-zero"), headerKey = null)
        }
        assertFailsWith<IllegalArgumentException> {
            payments.pay(PaymentRequestDto(accountId.toString(), -500L, "Merchant", "idem-neg"), headerKey = null)
        }
        assertEquals(10_000L, currentBalance(accountId))
        assertEquals(0L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(0L, transaction { OutboxEventsTable.selectAll().count() })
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
