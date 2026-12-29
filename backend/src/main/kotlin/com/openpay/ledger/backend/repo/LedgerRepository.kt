package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.model.AccountDiscrepancyDto
import com.openpay.ledger.backend.model.AccountJournalDto
import com.openpay.ledger.backend.model.AccountJournalTotalsDto
import com.openpay.ledger.backend.model.JournalEntryDto
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.LedgerLineDto
import com.openpay.ledger.backend.model.ReconciliationReportDto
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

object SystemAccounts {
    val TREASURY_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
    val MERCHANT_CLEARING_ID: UUID = UUID.fromString("00000000-0000-0000-0000-000000000002")
    const val TREASURY_NAME = "OpenPay Treasury"
    const val TREASURY_EMAIL = "treasury@openpay.local"
    const val MERCHANT_CLEARING_NAME = "OpenPay Merchant Clearing"
    const val MERCHANT_CLEARING_EMAIL = "clearing@openpay.local"
}

class UnbalancedJournalException(message: String) : IllegalStateException(message)

data class LedgerLineSpec(
    val accountId: UUID,
    val direction: LedgerDirection,
    val amountCents: Long,
)

data class JournalEntryDraft(
    val transactionId: UUID?,
    val idempotencyKey: String?,
    val entryType: JournalEntryType,
    val description: String,
    val lines: List<LedgerLineSpec>,
)

/**
 * Append-only double-entry bookkeeping repository.
 *
 * Every journal entry must contain at least two positive-amount lines and satisfy
 * `SUM(DEBIT) == SUM(CREDIT)` before any row is persisted. No update or delete
 * operations are exposed; corrections must be recorded as new journal entries.
 */
class LedgerRepository {
    companion object {
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
    }

    fun validateBalanced(lines: List<LedgerLineSpec>) {
        require(lines.size >= 2) { "Journal entry requires at least two ledger lines" }
        var debitTotal = 0L
        var creditTotal = 0L
        for (line in lines) {
            require(line.amountCents > 0L) { "Ledger line amountCents must be positive" }
            when (line.direction) {
                LedgerDirection.DEBIT -> debitTotal = Math.addExact(debitTotal, line.amountCents)
                LedgerDirection.CREDIT -> creditTotal = Math.addExact(creditTotal, line.amountCents)
            }
        }
        if (debitTotal <= 0L || debitTotal != creditTotal) {
            throw UnbalancedJournalException(
                "Unbalanced journal entry: debit=$debitTotal, credit=$creditTotal",
            )
        }
    }

    /** Inserts a balanced journal entry and its lines inside the caller's active transaction. */
    fun recordEntryInTransaction(
        draft: JournalEntryDraft,
        now: OffsetDateTime = OffsetDateTime.now(),
    ): UUID {
        validateBalanced(draft.lines)
        val entryId = UUID.randomUUID()
        JournalEntriesTable.insert {
            it[id] = entryId
            it[transactionId] = draft.transactionId
            it[idempotencyKey] = draft.idempotencyKey
            it[entryType] = draft.entryType.name
            it[description] = draft.description
            it[createdAt] = now
        }
        for (line in draft.lines) {
            LedgerLinesTable.insert {
                it[id] = UUID.randomUUID()
                it[journalEntryId] = entryId
                it[accountId] = line.accountId
                it[direction] = line.direction.name
                it[amountCents] = line.amountCents
                it[createdAt] = now
            }
        }
        return entryId
    }

    fun recordEntry(draft: JournalEntryDraft, now: OffsetDateTime = OffsetDateTime.now()): UUID =
        transaction { recordEntryInTransaction(draft, now) }

    /** Ensures a system contra-account exists without racing under concurrent transactions. */
    fun ensureSystemAccountInTransaction(
        accountId: UUID,
        ownerName: String,
        email: String,
        currency: String = "BRL",
        now: OffsetDateTime = OffsetDateTime.now(),
    ) {
        val exists = AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .limit(1)
            .any()
        if (exists) return
        AccountsTable.insertIgnore {
            it[id] = accountId
            it[AccountsTable.ownerName] = ownerName
            it[AccountsTable.email] = email
            it[balance] = 0L
            it[AccountsTable.currency] = currency
            it[status] = "ACTIVE"
            it[createdAt] = now
            it[updatedAt] = now
        }
    }

    /**
     * Returns bounded, deterministically ordered journal entries for [accountId]
     * (`created_at DESC, id DESC`), while `debitTotalCents` and `creditTotalCents`
     * always reflect the account's full totals across all persisted ledger lines.
     */
    fun getAccountJournal(
        accountId: UUID,
        limit: Int = DEFAULT_LIST_LIMIT,
        offset: Long = 0L,
    ): AccountJournalDto? = transaction {
        require(limit in 1..MAX_LIST_LIMIT) { "limit must be between 1 and $MAX_LIST_LIMIT" }
        require(offset >= 0L) { "offset must be non-negative" }
        val accountExists = AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .limit(1)
            .any()
        if (!accountExists) return@transaction null

        val (debitTotal, creditTotal) = fetchAccountLedgerTotals(accountId)
        val entries = fetchPagedJournalEntries(accountId, limit, offset)
        AccountJournalDto(accountId.toString(), debitTotal, creditTotal, entries)
    }

    /** Returns full-account debit/credit totals across all persisted ledger lines. */
    fun getAccountLedgerTotals(accountId: UUID): AccountJournalTotalsDto = transaction {
        val (debitTotal, creditTotal) = fetchAccountLedgerTotals(accountId)
        AccountJournalTotalsDto(debitTotalCents = debitTotal, creditTotalCents = creditTotal)
    }

    private fun fetchPagedJournalEntries(accountId: UUID, limit: Int, offset: Long): List<JournalEntryDto> {
        val accountEntryIds = LedgerLinesTable
            .select(LedgerLinesTable.journalEntryId)
            .where { LedgerLinesTable.accountId eq accountId }
            .withDistinct()

        val entryRows = JournalEntriesTable
            .selectAll()
            .where { JournalEntriesTable.id inSubQuery accountEntryIds }
            .orderBy(JournalEntriesTable.createdAt to SortOrder.DESC, JournalEntriesTable.id to SortOrder.DESC)
            .limit(limit)
            .offset(offset)
            .toList()
        if (entryRows.isEmpty()) return emptyList()

        val pageEntryIds = entryRows.map { it[JournalEntriesTable.id] }
        val linesByEntry = LedgerLinesTable
            .selectAll()
            .where { LedgerLinesTable.journalEntryId inList pageEntryIds }
            .orderBy(LedgerLinesTable.createdAt to SortOrder.ASC, LedgerLinesTable.id to SortOrder.ASC)
            .map(::rowToLineDto)
            .groupBy { it.first }

        return entryRows.map { row ->
            rowToEntryDto(row, linesByEntry[row[JournalEntriesTable.id]].orEmpty().map { it.second })
        }
    }

    /** Returns global `(debitTotalCents, creditTotalCents)` across all persisted ledger lines. */
    fun ledgerTotals(): Pair<Long, Long> = transaction {
        var debitTotal = 0L
        var creditTotal = 0L
        LedgerLinesTable.selectAll().forEach { row ->
            val amount = row[LedgerLinesTable.amountCents]
            when (LedgerDirection.valueOf(row[LedgerLinesTable.direction])) {
                LedgerDirection.DEBIT -> debitTotal = Math.addExact(debitTotal, amount)
                LedgerDirection.CREDIT -> creditTotal = Math.addExact(creditTotal, amount)
            }
        }
        debitTotal to creditTotal
    }

    /**
     * Reconciles cached `accounts.balance` against net `ledger_lines` (`SUM(CREDIT) - SUM(DEBIT)`)
     * for every customer account and `SystemAccounts.MERCHANT_CLEARING_ID`.
     * `SystemAccounts.TREASURY_ID` is pinned at `0` by `CHECK (balance >= 0)` and verified via the
     * global double-entry invariant (`totalDebitCents == totalCreditCents`).
     */
    fun reconcile(): ReconciliationReportDto = transaction {
        val ledgerByAccount = fetchLedgerSumsByAccount()
        val (totalDebit, totalCredit) = sumLedgerTotals(ledgerByAccount)
        val (checkedAccounts, discrepancies) = findBalanceDiscrepancies(ledgerByAccount)
        ReconciliationReportDto(
            balanced = discrepancies.isEmpty() && totalDebit == totalCredit,
            checkedAccounts = checkedAccounts,
            discrepancies = discrepancies,
            totalDebitCents = totalDebit,
            totalCreditCents = totalCredit,
        )
    }

    private fun sumLedgerTotals(ledgerByAccount: Map<UUID, Pair<Long, Long>>): Pair<Long, Long> {
        var totalDebit = 0L
        var totalCredit = 0L
        ledgerByAccount.values.forEach { (debit, credit) ->
            totalDebit = Math.addExact(totalDebit, debit)
            totalCredit = Math.addExact(totalCredit, credit)
        }
        return totalDebit to totalCredit
    }

    private fun findBalanceDiscrepancies(
        ledgerByAccount: Map<UUID, Pair<Long, Long>>,
    ): Pair<Int, List<AccountDiscrepancyDto>> {
        val discrepancies = mutableListOf<AccountDiscrepancyDto>()
        var checkedAccounts = 0
        AccountsTable.selectAll().orderBy(AccountsTable.id to SortOrder.ASC).forEach { row ->
            val accountId = row[AccountsTable.id]
            if (accountId == SystemAccounts.TREASURY_ID) return@forEach
            checkedAccounts++
            checkAccountBalance(accountId, row[AccountsTable.balance], ledgerByAccount[accountId])
                ?.let(discrepancies::add)
        }
        return checkedAccounts to discrepancies
    }

    private fun checkAccountBalance(
        accountId: UUID,
        cachedBalance: Long,
        ledgerSums: Pair<Long, Long>?,
    ): AccountDiscrepancyDto? {
        val (debit, credit) = ledgerSums ?: (0L to 0L)
        val net = Math.subtractExact(credit, debit)
        if (cachedBalance == net) return null
        return AccountDiscrepancyDto(
            accountId = accountId.toString(),
            cachedBalanceCents = cachedBalance,
            ledgerBalanceCents = net,
            deltaCents = Math.subtractExact(cachedBalance, net),
        )
    }

    private fun fetchLedgerSumsByAccount(): Map<UUID, Pair<Long, Long>> {
        val sql = """
            SELECT account_id,
                   COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount_cents ELSE 0 END), 0) AS debit_total,
                   COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_cents ELSE 0 END), 0) AS credit_total
            FROM ledger_lines
            GROUP BY account_id
        """.trimIndent()
        val conn = TransactionManager.current().connection.connection as Connection
        return conn.prepareStatement(sql).use { stmt ->
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val id = rs.getObject("account_id", UUID::class.java)
                        put(id, rs.getLong("debit_total") to rs.getLong("credit_total"))
                    }
                }
            }
        }
    }

    private fun fetchAccountLedgerTotals(accountId: UUID): Pair<Long, Long> {
        val sql = """
            SELECT COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount_cents ELSE 0 END), 0) AS debit_total,
                   COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_cents ELSE 0 END), 0) AS credit_total
            FROM ledger_lines
            WHERE account_id = ?
        """.trimIndent()
        val conn = TransactionManager.current().connection.connection as Connection
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, accountId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getLong("debit_total") to rs.getLong("credit_total") else 0L to 0L
            }
        }
    }

    private fun rowToLineDto(row: ResultRow): Pair<UUID, LedgerLineDto> =
        row[LedgerLinesTable.journalEntryId] to LedgerLineDto(
            id = row[LedgerLinesTable.id].toString(),
            accountId = row[LedgerLinesTable.accountId].toString(),
            direction = LedgerDirection.valueOf(row[LedgerLinesTable.direction]),
            amountCents = row[LedgerLinesTable.amountCents],
            createdAtIso = row[LedgerLinesTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )

    private fun rowToEntryDto(row: ResultRow, lines: List<LedgerLineDto>): JournalEntryDto =
        JournalEntryDto(
            id = row[JournalEntriesTable.id].toString(),
            transactionId = row[JournalEntriesTable.transactionId]?.toString(),
            idempotencyKey = row[JournalEntriesTable.idempotencyKey],
            entryType = JournalEntryType.valueOf(row[JournalEntriesTable.entryType]),
            description = row[JournalEntriesTable.description],
            createdAtIso = row[JournalEntriesTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            lines = lines,
        )
}
