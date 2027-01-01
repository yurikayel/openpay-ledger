package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.PaymentCompletedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.PaymentResultDto
import com.openpay.ledger.backend.model.PaymentSummaryDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.PaymentOutcome
import kotlinx.serialization.json.Json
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
        val spec = validatePaymentSpec(request, headerKey)
        return try {
            val outcome = runIdempotent(spec) { executePayment(spec, request, requestId) }
            metrics?.recordPaymentOutcome(
                if (outcome.replayed) PaymentOutcome.IDEMPOTENT else PaymentOutcome.ACCEPTED,
            )
            outcome.dto
        } catch (ex: IdempotencyConflictException) {
            metrics?.recordPaymentOutcome(PaymentOutcome.CONFLICT)
            throw ex
        } catch (ex: IllegalArgumentException) {
            recordPaymentInvalidOutcome(ex)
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
        val outcome = runIdempotent(spec) { executeCredit(spec, entryType) }
        if (!outcome.replayed) {
            metrics?.recordCredit()
        }
        return outcome.dto
    }

    private fun validatePaymentSpec(request: PaymentRequestDto, headerKey: String?): IdempotencySpec = try {
        require(request.amountCents > 0) { "amountCents must be positive" }
        val resolvedKey = headerKey?.takeIf { it.isNotBlank() } ?: request.idempotencyKey
        require(resolvedKey.isNotBlank()) { "idempotencyKey must not be blank" }
        val accountId = UUID.fromString(request.accountId)
        IdempotencySpec(resolvedKey, accountId, request.amountCents, TYPE_DEBIT, request.counterparty)
    } catch (ex: IllegalArgumentException) {
        metrics?.recordPaymentOutcome(PaymentOutcome.INVALID)
        throw ex
    }

    private fun recordPaymentInvalidOutcome(ex: IllegalArgumentException) {
        val outcome = if (ex.message == INSUFFICIENT_FUNDS) {
            PaymentOutcome.INSUFFICIENT_FUNDS
        } else {
            PaymentOutcome.INVALID
        }
        metrics?.recordPaymentOutcome(outcome)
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
        recordTreasuryCreditEntry(spec, txId, entryType, currency, now)
        IdempotentResult(PaymentResultDto(transactionId = txId.toString(), newBalanceCents = newBalance), replayed = false)
    }

    private fun recordTreasuryCreditEntry(
        spec: IdempotencySpec,
        txId: UUID,
        entryType: JournalEntryType,
        currency: String,
        now: OffsetDateTime,
    ) {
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
