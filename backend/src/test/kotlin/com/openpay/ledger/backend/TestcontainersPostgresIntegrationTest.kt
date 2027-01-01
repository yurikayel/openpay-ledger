package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.DatabaseFactory
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.repo.JournalEntryDraft
import com.openpay.ledger.backend.repo.LedgerLineSpec
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.SystemAccounts
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
class TestcontainersPostgresIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("openpay_tc")
            .withUsername("openpay")
            .withPassword("openpay_tc_password")
    }

    @Test
    fun containerizedPostgresAppliesFlywayV1ToV3AndEnforcesImmutabilityAndSkipLocked() {
        val dataSource = createContainerDataSource()
        val previousDb = TransactionManager.defaultDatabase
        try {
            DatabaseFactory.migrateIfPostgreSql(dataSource, postgres.jdbcUrl)
            val tcDb = Database.connect(dataSource)
            TransactionManager.defaultDatabase = tcDb

            assertSchemaAndSystemAccounts(tcDb)
            val accountId = insertContainerAccount(tcDb)
            val (entryId, refundTxId) = recordCheckEntries(tcDb, accountId)
            assertAppendOnlyTriggers(tcDb, entryId)
            assertSkipLockedClaim(refundTxId)
        } finally {
            TransactionManager.defaultDatabase = previousDb
            dataSource.close()
        }
    }

    private fun createContainerDataSource(): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = postgres.jdbcUrl
            username = postgres.username
            password = postgres.password
            maximumPoolSize = 4
        },
    )

    private fun assertSchemaAndSystemAccounts(tcDb: Database) {
        val appliedVersions = transaction(tcDb) {
            exec("SELECT version FROM flyway_schema_history WHERE success = true ORDER BY installed_rank") { rs ->
                buildList {
                    while (rs.next()) {
                        rs.getString("version")?.let(::add)
                    }
                }
            }.orEmpty()
        }
        assertEquals(listOf("1", "2", "3"), appliedVersions)

        val seededIds = transaction(tcDb) {
            AccountsTable.selectAll()
                .where {
                    AccountsTable.id inList listOf(
                        SystemAccounts.TREASURY_ID,
                        SystemAccounts.MERCHANT_CLEARING_ID,
                    )
                }
                .map { it[AccountsTable.id] }
                .toSet()
        }
        assertEquals(setOf(SystemAccounts.TREASURY_ID, SystemAccounts.MERCHANT_CLEARING_ID), seededIds)
    }

    private fun insertContainerAccount(tcDb: Database): UUID {
        val accountId = UUID.randomUUID()
        transaction(tcDb) {
            AccountsTable.insert {
                it[id] = accountId
                it[ownerName] = "Container Holder"
                it[email] = "tc-${UUID.randomUUID()}@example.test"
                it[balance] = 2_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
        return accountId
    }

    private fun recordCheckEntries(tcDb: Database, accountId: UUID): Pair<UUID, UUID> {
        val entryId = LedgerRepository().recordEntry(
            JournalEntryDraft(
                transactionId = null,
                idempotencyKey = "tc-entry-${UUID.randomUUID()}",
                entryType = JournalEntryType.CREDIT,
                description = "Testcontainers immutability check",
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.TREASURY_ID, LedgerDirection.DEBIT, 750L),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, 750L),
                ),
            ),
        )
        // Verify V3 check constraints allow REFUNDED status and REFUND entry type.
        val refundTxId = UUID.randomUUID()
        transaction(tcDb) {
            TransactionsTable.insert {
                it[id] = refundTxId
                it[TransactionsTable.accountId] = accountId
                it[type] = "DEBIT"
                it[amount] = 250L
                it[counterparty] = "TC Refund Check"
                it[idempotencyKey] = "tc-v3-tx-${UUID.randomUUID()}"
                it[status] = "REFUNDED"
                it[createdAt] = OffsetDateTime.now()
            }
        }
        LedgerRepository().recordEntry(
            JournalEntryDraft(
                transactionId = refundTxId,
                idempotencyKey = "tc-v3-refund-${UUID.randomUUID()}",
                entryType = JournalEntryType.REFUND,
                description = "TC V3 constraint check",
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.DEBIT, 250L),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, 250L),
                ),
            ),
        )
        return entryId to refundTxId
    }

    private fun assertAppendOnlyTriggers(tcDb: Database, entryId: UUID) {
        val updateLineError = assertFailsWith<Exception> {
            transaction(tcDb) {
                exec("UPDATE ledger_lines SET amount_cents = 999 WHERE journal_entry_id = '$entryId'")
            }
        }
        assertTrue(updateLineError.message.orEmpty().contains("append-only"))

        val deleteEntryError = assertFailsWith<Exception> {
            transaction(tcDb) {
                exec("DELETE FROM journal_entries WHERE id = '$entryId'")
            }
        }
        assertTrue(deleteEntryError.message.orEmpty().contains("append-only"))
    }

    private fun assertSkipLockedClaim(refundTxId: UUID) {
        // Verify PostgreSQL FOR UPDATE SKIP LOCKED outbox claim path executes cleanly.
        val outbox = OutboxRepository()
        val eventId = outbox.enqueue(
            OutboxDraft(
                aggregateType = "payment",
                aggregateId = refundTxId,
                eventType = "PAYMENT_REFUNDED",
                payload = """{"tx":"$refundTxId"}""",
            ),
        )
        val claimed = outbox.claimPending(limit = 10)
        assertEquals(listOf(eventId.toString()), claimed.map { it.id })
    }
}
