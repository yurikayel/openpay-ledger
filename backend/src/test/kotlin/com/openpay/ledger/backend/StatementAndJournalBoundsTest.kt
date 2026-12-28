package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountJournalDto
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.TransactionDto
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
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

class StatementAndJournalBoundsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val txListSerializer = ListSerializer(TransactionDto.serializer())
    private val baseTime = OffsetDateTime.of(2026, 7, 1, 10, 0, 0, 0, ZoneOffset.UTC)
    private lateinit var accountId: UUID
    private lateinit var contraAccountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_statement_journal_bounds",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        accountId = insertAccount("Primary Holder")
        contraAccountId = insertAccount("Contra Holder")
    }

    @Test
    fun statementDefaultLimitIs50AndOrdersDeterministically() = testApplication {
        val tieA = insertTransaction(accountId, baseTime.plusHours(2), amountCents = 100L)
        val tieB = insertTransaction(accountId, baseTime.plusHours(2), amountCents = 200L)
        val olderIds = (0 until 55).map { idx ->
            insertTransaction(accountId, baseTime.plusSeconds(idx.toLong()), amountCents = 10L + idx)
        }
        configureApp()

        val items = getStatement("/api/v1/accounts/$accountId/statement")
        assertEquals(StatementRepository.DEFAULT_LIST_LIMIT, items.size)
        val expectedTie = listOf(tieA.toString(), tieB.toString()).sortedDescending()
        assertEquals(expectedTie, items.take(2).map { it.id })
        assertEquals(olderIds.last().toString(), items[2].id)
    }

    @Test
    fun statementSupportsCustomLimitAndOffsetPagination() = testApplication {
        val ids = (0 until 5).map { idx ->
            insertTransaction(accountId, baseTime.plusSeconds(idx.toLong()), amountCents = 100L + idx)
        }.reversed().map { it.toString() }
        configureApp()

        val page0 = getStatement("/api/v1/accounts/$accountId/statement?limit=2&offset=0")
        val page1 = getStatement("/api/v1/accounts/$accountId/statement?limit=2&offset=2")
        val page2 = getStatement("/api/v1/accounts/$accountId/statement?limit=2&offset=4")
        val pastEnd = getStatement("/api/v1/accounts/$accountId/statement?limit=2&offset=10")

        assertEquals(ids.subList(0, 2), page0.map { it.id })
        assertEquals(ids.subList(2, 4), page1.map { it.id })
        assertEquals(ids.subList(4, 5), page2.map { it.id })
        assertTrue(pastEnd.isEmpty())
    }

    @Test
    fun statementRejectsInvalidParamsAndReturns404ForUnknownAccount() = testApplication {
        configureApp()

        assertInvalidPaginationRejected("/api/v1/accounts/$accountId/statement")
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/accounts/not-a-uuid/statement").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/accounts/${UUID.randomUUID()}/statement").status)
    }

    @Test
    fun journalDefaultLimitIs50OrdersDeterministicallyAndPreservesFullTotals() = testApplication {
        val tieA = insertBalancedEntry(baseTime.plusHours(2), LedgerDirection.CREDIT, 500L)
        val tieB = insertBalancedEntry(baseTime.plusHours(2), LedgerDirection.DEBIT, 200L)
        val olderIds = (0 until 55).map { idx ->
            val dir = if (idx % 2 == 0) LedgerDirection.CREDIT else LedgerDirection.DEBIT
            insertBalancedEntry(baseTime.plusSeconds(idx.toLong()), dir, 100L)
        }
        configureApp()

        val journal = getJournal("/api/v1/accounts/$accountId/journal")
        assertEquals(LedgerRepository.DEFAULT_LIST_LIMIT, journal.entries.size)
        val expectedTie = listOf(tieA.toString(), tieB.toString()).sortedDescending()
        assertEquals(expectedTie, journal.entries.take(2).map { it.id })
        assertEquals(olderIds.last().toString(), journal.entries[2].id)
        // 55 older: indices 0..54 -> 28 credits (2_800) + 27 debits (2_700), plus tieA (+500 cr) & tieB (+200 dr)
        assertEquals(3_300L, journal.creditTotalCents)
        assertEquals(2_900L, journal.debitTotalCents)
    }

    @Test
    fun journalSupportsCustomLimitAndOffsetPaginationWithStableTotals() = testApplication {
        val ids = (0 until 5).map { idx ->
            val dir = if (idx % 2 == 0) LedgerDirection.CREDIT else LedgerDirection.DEBIT
            insertBalancedEntry(baseTime.plusSeconds(idx.toLong()), dir, 100L)
        }.reversed().map { it.toString() }
        configureApp()

        val page0 = getJournal("/api/v1/accounts/$accountId/journal?limit=2&offset=0")
        val page1 = getJournal("/api/v1/accounts/$accountId/journal?limit=2&offset=2")
        val page2 = getJournal("/api/v1/accounts/$accountId/journal?limit=2&offset=4")
        val pastEnd = getJournal("/api/v1/accounts/$accountId/journal?limit=2&offset=10")

        assertEquals(ids.subList(0, 2), page0.entries.map { it.id })
        assertEquals(ids.subList(2, 4), page1.entries.map { it.id })
        assertEquals(ids.subList(4, 5), page2.entries.map { it.id })
        assertTrue(pastEnd.entries.isEmpty())
        listOf(page0, page1, page2, pastEnd).forEach { page ->
            assertEquals(300L, page.creditTotalCents)
            assertEquals(200L, page.debitTotalCents)
        }
    }

    @Test
    fun journalRejectsInvalidParamsAndReturns404ForUnknownAccount() = testApplication {
        configureApp()

        assertInvalidPaginationRejected("/api/v1/accounts/$accountId/journal")
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/accounts/not-a-uuid/journal").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/accounts/${UUID.randomUUID()}/journal").status)
    }

    private fun ApplicationTestBuilder.configureApp() {
        application {
            module(outboxWorkerConfig = OutboxWorkerConfig(enabled = false))
        }
    }

    private suspend fun ApplicationTestBuilder.assertInvalidPaginationRejected(basePath: String) {
        listOf(
            "$basePath?limit=0",
            "$basePath?limit=-1",
            "$basePath?limit=201",
            "$basePath?limit=abc",
            "$basePath?limit=",
            "$basePath?limit=1&limit=2",
            "$basePath?offset=-1",
            "$basePath?offset=abc",
            "$basePath?offset=",
            "$basePath?offset=0&offset=1",
        ).forEach { path ->
            val resp = client.get(path)
            assertEquals(HttpStatusCode.BadRequest, resp.status, "Expected 400 for $path")
        }
    }

    private suspend fun ApplicationTestBuilder.getStatement(path: String): List<TransactionDto> {
        val resp = client.get(path)
        assertEquals(HttpStatusCode.OK, resp.status, "Expected 200 for $path")
        return json.decodeFromString(txListSerializer, resp.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.getJournal(path: String): AccountJournalDto {
        val resp = client.get(path)
        assertEquals(HttpStatusCode.OK, resp.status, "Expected 200 for $path")
        return json.decodeFromString(AccountJournalDto.serializer(), resp.bodyAsText())
    }

    private fun insertAccount(name: String): UUID {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now(ZoneOffset.UTC)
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

    private fun insertTransaction(targetAccountId: UUID, createdAt: OffsetDateTime, amountCents: Long): UUID {
        val id = UUID.randomUUID()
        transaction {
            TransactionsTable.insert {
                it[TransactionsTable.id] = id
                it[accountId] = targetAccountId
                it[type] = "DEBIT"
                it[amount] = amountCents
                it[counterparty] = "Store"
                it[idempotencyKey] = "stmt-$id"
                it[status] = "COMPLETED"
                it[TransactionsTable.createdAt] = createdAt
            }
        }
        return id
    }

    private fun insertBalancedEntry(
        createdAt: OffsetDateTime,
        accountDirection: LedgerDirection,
        amountCents: Long,
    ): UUID {
        val entryId = UUID.randomUUID()
        val opposite = if (accountDirection == LedgerDirection.DEBIT) {
            LedgerDirection.CREDIT
        } else {
            LedgerDirection.DEBIT
        }
        transaction {
            JournalEntriesTable.insert {
                it[id] = entryId
                it[transactionId] = null
                it[idempotencyKey] = "jrnl-$entryId"
                it[entryType] = JournalEntryType.ADJUSTMENT.name
                it[description] = "Pagination test entry"
                it[JournalEntriesTable.createdAt] = createdAt
            }
            insertLedgerLine(entryId, accountId, accountDirection, amountCents, createdAt)
            insertLedgerLine(entryId, contraAccountId, opposite, amountCents, createdAt)
        }
        return entryId
    }

    private fun insertLedgerLine(
        entryId: UUID,
        targetAccountId: UUID,
        direction: LedgerDirection,
        amountCents: Long,
        createdAt: OffsetDateTime,
    ) {
        LedgerLinesTable.insert {
            it[id] = UUID.randomUUID()
            it[journalEntryId] = entryId
            it[accountId] = targetAccountId
            it[LedgerLinesTable.direction] = direction.name
            it[LedgerLinesTable.amountCents] = amountCents
            it[LedgerLinesTable.createdAt] = createdAt
        }
    }
}
