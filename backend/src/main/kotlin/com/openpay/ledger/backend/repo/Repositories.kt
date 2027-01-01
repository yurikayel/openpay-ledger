package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AuditEventDto
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.PaymentCompletedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.PaymentResultDto
import com.openpay.ledger.backend.model.PaymentSummaryDto
import com.openpay.ledger.backend.model.TransactionDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.PaymentOutcome
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.minus
import org.jetbrains.exposed.sql.SqlExpressionBuilder.plus
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.sql.SQLException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

class IdempotencyConflictException(message: String) : RuntimeException(message)

class AccountRepository {
    fun list(): List<AccountDto> = transaction {
        AccountsTable.selectAll().map { row ->
            AccountDto(
                id = row[AccountsTable.id].toString(),
                ownerName = row[AccountsTable.ownerName],
                email = row[AccountsTable.email],
                balanceCents = row[AccountsTable.balance],
                currency = row[AccountsTable.currency],
                status = row[AccountsTable.status],
            )
        }
    }

    fun get(id: UUID): AccountDto? = transaction {
        AccountsTable.selectAll().where { AccountsTable.id eq id }.firstOrNull()?.let { row ->
            AccountDto(
                id = row[AccountsTable.id].toString(),
                ownerName = row[AccountsTable.ownerName],
                email = row[AccountsTable.email],
                balanceCents = row[AccountsTable.balance],
                currency = row[AccountsTable.currency],
                status = row[AccountsTable.status],
            )
        }
    }

    fun setBlocked(id: UUID, blocked: Boolean, actor: String): Boolean = transaction {
        val status = if (blocked) "BLOCKED" else "ACTIVE"
        val updated = AccountsTable.update({ AccountsTable.id eq id }) {
            it[AccountsTable.status] = status
            it[updatedAt] = OffsetDateTime.now()
        }
        if (updated == 0) return@transaction false
        AuditEventsTable.insert {
            it[AuditEventsTable.id] = UUID.randomUUID()
            it[AuditEventsTable.actor] = actor
            it[AuditEventsTable.action] = if (blocked) "BLOCK" else "UNBLOCK"
            it[AuditEventsTable.entityType] = "account"
            it[AuditEventsTable.entityId] = id
            it[AuditEventsTable.createdAt] = OffsetDateTime.now()
        }
        true
    }
}

class StatementRepository {
    companion object {
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
    }

    fun list(
        accountId: UUID,
        limit: Int = DEFAULT_LIST_LIMIT,
        offset: Long = 0L,
    ): List<TransactionDto>? = transaction {
        require(limit in 1..MAX_LIST_LIMIT) { "limit must be between 1 and $MAX_LIST_LIMIT" }
        require(offset >= 0L) { "offset must be non-negative" }
        val accountExists = AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .limit(1)
            .any()
        if (!accountExists) return@transaction null
        TransactionsTable
            .selectAll()
            .where { TransactionsTable.accountId eq accountId }
            .orderBy(TransactionsTable.createdAt to SortOrder.DESC, TransactionsTable.id to SortOrder.DESC)
            .limit(limit)
            .offset(offset)
            .map { row ->
                TransactionDto(
                    id = row[TransactionsTable.id].toString(),
                    accountId = row[TransactionsTable.accountId].toString(),
                    type = row[TransactionsTable.type],
                    amountCents = row[TransactionsTable.amount],
                    counterparty = row[TransactionsTable.counterparty],
                    createdAtIso = row[TransactionsTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                )
            }
    }
}

class PaymentRepository(
    private val outbox: OutboxRepository = OutboxRepository(),
    private val ledger: LedgerRepository = LedgerRepository(),
    private val metrics: LedgerMetrics? = null,
) {
    private data class IdempotentResult(val dto: PaymentResultDto, val replayed: Boolean)

    private data class IdempotencySpec(
        val key: String,
        val accountId: UUID,
        val amountCents: Long,
        val expectedType: String,
        val counterparty: String,
    )

    private companion object {
        const val INSUFFICIENT_FUNDS = "Insufficient funds"
        const val UNIQUE_VIOLATION_SQL_STATE = "23505"
        const val TYPE_DEBIT = "DEBIT"
        const val TYPE_CREDIT = "CREDIT"
    }

    fun findSummary(id: UUID): PaymentSummaryDto? = transaction {
        TransactionsTable.selectAll()
            .where { TransactionsTable.id eq id }
            .firstOrNull()
            ?.let { row ->
                PaymentSummaryDto(
                    id = row[TransactionsTable.id].toString(),
                    accountId = row[TransactionsTable.accountId].toString(),
                    type = row[TransactionsTable.type],
                    amountCents = row[TransactionsTable.amount],
                    status = row[TransactionsTable.status],
                    counterparty = row[TransactionsTable.counterparty],
                    createdAt = row[TransactionsTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                )
            }
    }

    fun pay(request: PaymentRequestDto, headerKey: String?, requestId: String? = null): PaymentResultDto {
        val (accountId, key) = try {
            require(request.amountCents > 0) { "amountCents must be positive" }
            val resolvedKey = headerKey?.takeIf { it.isNotBlank() } ?: request.idempotencyKey
            require(resolvedKey.isNotBlank()) { "idempotencyKey must not be blank" }
            UUID.fromString(request.accountId) to resolvedKey
        } catch (ex: IllegalArgumentException) {
            metrics?.recordPaymentOutcome(PaymentOutcome.INVALID)
            throw ex
        }

        val spec = IdempotencySpec(key, accountId, request.amountCents, TYPE_DEBIT, request.counterparty)
        return try {
            val outcome = runIdempotent(spec) {
                executePayment(spec, request, requestId)
            }
            metrics?.recordPaymentOutcome(
                if (outcome.replayed) PaymentOutcome.IDEMPOTENT else PaymentOutcome.ACCEPTED,
            )
            outcome.dto
        } catch (ex: IdempotencyConflictException) {
            metrics?.recordPaymentOutcome(PaymentOutcome.CONFLICT)
            throw ex
        } catch (ex: IllegalArgumentException) {
            val metricOutcome = if (ex.message == INSUFFICIENT_FUNDS) {
                PaymentOutcome.INSUFFICIENT_FUNDS
            } else {
                PaymentOutcome.INVALID
            }
            metrics?.recordPaymentOutcome(metricOutcome)
            throw ex
        }
    }

    /**
     * Credits an account and records a balanced double-entry journal entry against
     * `SystemAccounts.TREASURY_ID` (`DEBIT treasury`, `CREDIT account`).
     * The treasury row balance is not decremented below zero; its net issued position
     * is tracked authoritatively in `ledger_lines`.
     */
    fun credit(
        accountId: UUID,
        amountCents: Long,
        idempotencyKey: String,
        reason: String = "Account credit",
        entryType: JournalEntryType = JournalEntryType.CREDIT,
    ): PaymentResultDto {
        require(amountCents > 0) { "amountCents must be positive" }
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(entryType != JournalEntryType.PAYMENT) { "credit requires CREDIT or ADJUSTMENT entryType" }

        val spec = IdempotencySpec(idempotencyKey, accountId, amountCents, TYPE_CREDIT, reason)
        val outcome = runIdempotent(spec) {
            executeCredit(spec, entryType)
        }
        if (!outcome.replayed) {
            metrics?.recordCredit()
        }
        return outcome.dto
    }

    private fun runIdempotent(
        spec: IdempotencySpec,
        action: () -> IdempotentResult,
    ): IdempotentResult = try {
        action()
    } catch (ex: Throwable) {
        if (isUniqueConstraintViolation(ex) || ex.message == INSUFFICIENT_FUNDS) {
            transaction { findExistingTransaction(spec) }
                ?.let { return IdempotentResult(it, replayed = true) }
        }
        throw ex
    }

    private fun executePayment(
        spec: IdempotencySpec,
        request: PaymentRequestDto,
        requestId: String?,
    ): IdempotentResult = transaction {
        findExistingTransaction(spec)
            ?.let { return@transaction IdempotentResult(it, replayed = true) }

        val now = OffsetDateTime.now()
        val (newBalance, currency) = debitAccount(spec.accountId, spec.amountCents, now)
        val txId = insertTransaction(spec.accountId, TYPE_DEBIT, spec.amountCents, spec.counterparty, spec.key, now)
        recordClearingCredit(spec.accountId, txId, request, spec.key, currency, now)
        enqueuePaymentOutbox(txId, request, spec.key, newBalance, now, requestId)

        IdempotentResult(PaymentResultDto(transactionId = txId.toString(), newBalanceCents = newBalance), replayed = false)
    }

    private fun executeCredit(
        spec: IdempotencySpec,
        entryType: JournalEntryType,
    ): IdempotentResult = transaction {
        findExistingTransaction(spec)
            ?.let { return@transaction IdempotentResult(it, replayed = true) }

        val now = OffsetDateTime.now()
        val (newBalance, currency) = creditAccount(spec.accountId, spec.amountCents, now)
        val txId = insertTransaction(spec.accountId, TYPE_CREDIT, spec.amountCents, spec.counterparty, spec.key, now)
        ledger.ensureSystemAccountInTransaction(
            accountId = SystemAccounts.TREASURY_ID,
            ownerName = SystemAccounts.TREASURY_NAME,
            email = SystemAccounts.TREASURY_EMAIL,
            currency = currency,
            now = now,
        )
        ledger.recordEntryInTransaction(
            JournalEntryDraft(
                transactionId = txId,
                idempotencyKey = spec.key,
                entryType = entryType,
                description = spec.counterparty,
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.TREASURY_ID, LedgerDirection.DEBIT, spec.amountCents),
                    LedgerLineSpec(spec.accountId, LedgerDirection.CREDIT, spec.amountCents),
                ),
            ),
            now = now,
        )
        IdempotentResult(PaymentResultDto(transactionId = txId.toString(), newBalanceCents = newBalance), replayed = false)
    }

    private fun recordClearingCredit(
        accountId: UUID,
        txId: UUID,
        request: PaymentRequestDto,
        key: String,
        currency: String,
        now: OffsetDateTime,
    ) {
        ledger.ensureSystemAccountInTransaction(
            accountId = SystemAccounts.MERCHANT_CLEARING_ID,
            ownerName = SystemAccounts.MERCHANT_CLEARING_NAME,
            email = SystemAccounts.MERCHANT_CLEARING_EMAIL,
            currency = currency,
            now = now,
        )
        incrementAccountBalance(SystemAccounts.MERCHANT_CLEARING_ID, request.amountCents, now)
        ledger.recordEntryInTransaction(
            JournalEntryDraft(
                transactionId = txId,
                idempotencyKey = key,
                entryType = JournalEntryType.PAYMENT,
                description = "Payment to ${request.counterparty}",
                lines = listOf(
                    LedgerLineSpec(accountId, LedgerDirection.DEBIT, request.amountCents),
                    LedgerLineSpec(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.CREDIT, request.amountCents),
                ),
            ),
            now = now,
        )
    }

    private fun findExistingTransaction(spec: IdempotencySpec): PaymentResultDto? {
        val existing = TransactionsTable
            .selectAll()
            .where { TransactionsTable.idempotencyKey eq spec.key }
            .firstOrNull() ?: return null
        val matches = existing[TransactionsTable.accountId] == spec.accountId &&
            existing[TransactionsTable.amount] == spec.amountCents &&
            existing[TransactionsTable.type] == spec.expectedType &&
            existing[TransactionsTable.counterparty] == spec.counterparty
        if (!matches) {
            throw IdempotencyConflictException(
                "Idempotency key '${spec.key}' already used with different payment parameters",
            )
        }
        val balance = AccountsTable.selectAll()
            .where { AccountsTable.id eq spec.accountId }
            .first()[AccountsTable.balance]
        return PaymentResultDto(
            transactionId = existing[TransactionsTable.id].toString(),
            newBalanceCents = balance,
        )
    }

    private fun debitAccount(accountId: UUID, amountCents: Long, now: OffsetDateTime): Pair<Long, String> {
        val updated = AccountsTable.update({
            (AccountsTable.id eq accountId) and
                (AccountsTable.status eq "ACTIVE") and
                (AccountsTable.balance greaterEq amountCents)
        }) {
            it[balance] = AccountsTable.balance - amountCents
            it[updatedAt] = now
        }
        if (updated == 0) {
            val account = AccountsTable.selectAll().where { AccountsTable.id eq accountId }.firstOrNull()
                ?: throw IllegalArgumentException("Account not found")
            if (account[AccountsTable.status] != "ACTIVE") {
                throw IllegalArgumentException("Account blocked")
            }
            throw IllegalArgumentException(INSUFFICIENT_FUNDS)
        }
        val row = AccountsTable.selectAll().where { AccountsTable.id eq accountId }.first()
        return row[AccountsTable.balance] to row[AccountsTable.currency]
    }

    private fun creditAccount(accountId: UUID, amountCents: Long, now: OffsetDateTime): Pair<Long, String> {
        val updated = incrementAccountBalance(accountId, amountCents, now)
        if (updated == 0) {
            throw IllegalArgumentException("Account not found")
        }
        val row = AccountsTable.selectAll().where { AccountsTable.id eq accountId }.first()
        return row[AccountsTable.balance] to row[AccountsTable.currency]
    }

    private fun incrementAccountBalance(accountId: UUID, amountCents: Long, now: OffsetDateTime): Int =
        AccountsTable.update({ AccountsTable.id eq accountId }) {
            it[balance] = AccountsTable.balance + amountCents
            it[updatedAt] = now
        }

    private fun isUniqueConstraintViolation(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is SQLException && (current.sqlState == UNIQUE_VIOLATION_SQL_STATE || current.errorCode == 23505)) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun insertTransaction(
        accountId: UUID,
        txType: String,
        amountCents: Long,
        counterparty: String,
        key: String,
        now: OffsetDateTime,
    ): UUID {
        val txId = UUID.randomUUID()
        TransactionsTable.insert {
            it[id] = txId
            it[TransactionsTable.accountId] = accountId
            it[type] = txType
            it[amount] = amountCents
            it[TransactionsTable.counterparty] = counterparty
            it[idempotencyKey] = key
            it[status] = "COMPLETED"
            it[createdAt] = now
        }
        return txId
    }

    private fun enqueuePaymentOutbox(
        txId: UUID,
        request: PaymentRequestDto,
        key: String,
        newBalance: Long,
        now: OffsetDateTime,
        requestId: String?,
    ) {
        val eventPayload = PaymentCompletedPayload(
            transactionId = txId.toString(),
            accountId = request.accountId,
            amountCents = request.amountCents,
            counterparty = request.counterparty,
            idempotencyKey = key,
            newBalanceCents = newBalance,
            occurredAtIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            requestId = requestId,
        )
        val draft = OutboxDraft(
            aggregateType = "payment",
            aggregateId = txId,
            eventType = "payment.completed",
            payload = Json.encodeToString(PaymentCompletedPayload.serializer(), eventPayload),
        )
        outbox.enqueueInTransaction(draft, now)
    }
}

class AuditRepository {
    companion object {
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
        const val MAX_FILTER_LENGTH = 64
    }

    fun list(
        limit: Int = DEFAULT_LIST_LIMIT,
        actor: String? = null,
        action: String? = null,
    ): List<AuditEventDto> = transaction {
        require(limit in 1..MAX_LIST_LIMIT) { "limit must be between 1 and $MAX_LIST_LIMIT" }
        val filters = buildList<Op<Boolean>> {
            if (actor != null) add(AuditEventsTable.actor eq actor)
            if (action != null) add(AuditEventsTable.action eq action)
        }
        val query = if (filters.isEmpty()) {
            AuditEventsTable.selectAll()
        } else {
            val predicate = filters.reduce { acc, next -> acc and next }
            AuditEventsTable.selectAll().where { predicate }
        }
        query
            .orderBy(AuditEventsTable.createdAt to SortOrder.DESC, AuditEventsTable.id to SortOrder.DESC)
            .limit(limit)
            .map { row ->
                AuditEventDto(
                    id = row[AuditEventsTable.id].toString(),
                    actor = row[AuditEventsTable.actor],
                    action = row[AuditEventsTable.action],
                    entityType = row[AuditEventsTable.entityType],
                    entityId = row[AuditEventsTable.entityId]?.toString(),
                    createdAtIso = row[AuditEventsTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                )
            }
    }
}
