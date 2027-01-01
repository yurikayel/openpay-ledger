package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.repo.JournalEntryDraft
import com.openpay.ledger.backend.repo.LedgerLineSpec
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.SystemAccounts
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FlywayMigrationTest {
    @Test
    fun flywayAppliesV1ToV3AndImmutabilityTriggersBlockMutation() {
        assumeTrue(
            TestDatabase.isExternalPostgreSql(),
            "Skipping Flyway PostgreSQL verification when OPENPAY_TEST_JDBC_URL is not PostgreSQL",
        )
        TestDatabase.connectAndReset(
            "openpay_flyway",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )

        assertFlywayVersionsAndSystemAccounts()
        val accountId = insertTriggerTestAccount()
        val entryId = recordImmutabilityCheckEntries(accountId)
        assertAppendOnlyTriggersBlockMutation(entryId)
    }

    private fun assertFlywayVersionsAndSystemAccounts() {
        val appliedVersions = transaction {
            exec("SELECT version FROM flyway_schema_history WHERE success = true ORDER BY installed_rank") { rs ->
                buildList {
                    while (rs.next()) {
                        rs.getString("version")?.let(::add)
                    }
                }
            }.orEmpty()
        }
        assertEquals(listOf("1", "2", "3"), appliedVersions)

        val seededIds = transaction {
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

    private fun insertTriggerTestAccount(): UUID {
        val accountId = UUID.randomUUID()
        transaction {
            AccountsTable.insert {
                it[id] = accountId
                it[ownerName] = "Trigger Holder"
                it[email] = "trigger-${UUID.randomUUID()}@example.test"
                it[balance] = 1_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
        return accountId
    }

    private fun recordImmutabilityCheckEntries(accountId: UUID): UUID {
        val entryId = LedgerRepository().recordEntry(
            JournalEntryDraft(
                transactionId = null,
                idempotencyKey = "flyway-trigger-${UUID.randomUUID()}",
                entryType = JournalEntryType.CREDIT,
                description = "Immutability check",
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.TREASURY_ID, LedgerDirection.DEBIT, 500L),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, 500L),
                ),
            ),
        )
        // Verify V3 check constraints allow REFUNDED status and REFUND journal entry type.
        val refundTxId = UUID.randomUUID()
        transaction {
            TransactionsTable.insert {
                it[id] = refundTxId
                it[TransactionsTable.accountId] = accountId
                it[type] = "DEBIT"
                it[amount] = 200L
                it[counterparty] = "V3 Check"
                it[idempotencyKey] = "flyway-v3-tx-${UUID.randomUUID()}"
                it[status] = "REFUNDED"
                it[createdAt] = OffsetDateTime.now()
            }
        }
        LedgerRepository().recordEntry(
            JournalEntryDraft(
                transactionId = refundTxId,
                idempotencyKey = "flyway-v3-refund-${UUID.randomUUID()}",
                entryType = JournalEntryType.REFUND,
                description = "V3 check constraint verification",
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.DEBIT, 200L),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, 200L),
                ),
            ),
        )
        return entryId
    }

    private fun assertAppendOnlyTriggersBlockMutation(entryId: UUID) {
        val updateLineError = assertFailsWith<Exception> {
            transaction {
                exec("UPDATE ledger_lines SET amount_cents = 999 WHERE journal_entry_id = '$entryId'")
            }
        }
        assertTrue(updateLineError.message.orEmpty().contains("append-only"))

        val deleteEntryError = assertFailsWith<Exception> {
            transaction {
                exec("DELETE FROM journal_entries WHERE id = '$entryId'")
            }
        }
        assertTrue(deleteEntryError.message.orEmpty().contains("append-only"))
    }
}
