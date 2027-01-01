package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.JournalEntryType
import com.openpay.ledger.backend.model.LedgerDirection
import com.openpay.ledger.backend.model.PaymentRefundedPayload
import com.openpay.ledger.backend.model.RefundRequestDto
import com.openpay.ledger.backend.model.RefundResultDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.RefundOutcomeMetric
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

sealed interface RefundOutcome {
    data class Refunded(val result: RefundResultDto, val replayed: Boolean) : RefundOutcome
    data object NotFound : RefundOutcome
    data class Conflict(val message: String) : RefundOutcome
    data class Invalid(val message: String) : RefundOutcome
}

/**
 * Atomic, idempotent, append-only compensating refund repository.
 *
 * Transitions a `COMPLETED` debit payment to `REFUNDED` via conditional `UPDATE`,
 * reverses cached balances (`clearing -> customer`), appends a balanced `REFUND`
 * journal entry without mutating existing ledger rows, emits a `PAYMENT_REFUNDED`
 * outbox event carrying `requestId`, and records an audit event.
 */
class RefundRepository(
    private val outbox: OutboxRepository = OutboxRepository(),
    private val ledger: LedgerRepository = LedgerRepository(),
    private val metrics: LedgerMetrics? = null,
) {
    private class ClearingBalanceException(message: String) : RuntimeException(message)

    private companion object {
        const val UNIQUE_VIOLATION_SQL_STATE = "23505"
        const val TYPE_DEBIT = "DEBIT"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_REFUNDED = "REFUNDED"
        const val EVENT_PAYMENT_REFUNDED = "PAYMENT_REFUNDED"
        const val MAX_IDEMPOTENCY_KEY_LENGTH = 128
        const val MAX_REASON_LENGTH = 200
        val CONTROL_CHARS = Regex("[\\p{Cntrl}]+")
    }

    fun refund(
        paymentId: UUID,
        headerKey: String?,
        request: RefundRequestDto?,
        actor: String,
        requestId: String? = null,
    ): RefundOutcome {
        val key = resolveKey(headerKey, request)
            ?: return recordAndReturn(RefundOutcome.Invalid("idempotencyKey must not be blank"))
        if (key.length > MAX_IDEMPOTENCY_KEY_LENGTH) {
            return recordAndReturn(RefundOutcome.Invalid("idempotencyKey must be at most $MAX_IDEMPOTENCY_KEY_LENGTH characters"))
        }
        val rawReason = request?.reason?.replace(CONTROL_CHARS, " ")?.trim()?.takeIf { it.isNotEmpty() }
        if (rawReason != null && rawReason.length > MAX_REASON_LENGTH) {
            return recordAndReturn(RefundOutcome.Invalid("reason must be at most $MAX_REASON_LENGTH characters"))
        }

        val outcome = executeWithConflictFallback(paymentId, key, rawReason, actor, requestId)
        return recordAndReturn(outcome)
    }

    private fun executeWithConflictFallback(
        paymentId: UUID,
        key: String,
        reason: String?,
        actor: String,
        requestId: String?,
    ): RefundOutcome = try {
        executeRefund(paymentId, key, reason, actor, requestId)
            ?: transaction { resolveNonRefundableOutcome(paymentId, key, reason) }
    } catch (ex: ClearingBalanceException) {
        RefundOutcome.Conflict(ex.message ?: "Insufficient merchant clearing balance for refund")
    } catch (ex: Throwable) {
        if (isUniqueConstraintViolation(ex)) {
            transaction { findExistingRefund(key, paymentId, reason) }
                ?: RefundOutcome.Conflict("Concurrent refund conflict for idempotency key '$key'")
        } else {
            throw ex
        }
    }

    private fun executeRefund(
        paymentId: UUID,
        key: String,
        reason: String?,
        actor: String,
        requestId: String?,
    ): RefundOutcome? = transaction {
        findExistingRefund(key, paymentId, reason)?.let { return@transaction it }

        val transitioned = TransactionsTable.update({
            (TransactionsTable.id eq paymentId) and
                (TransactionsTable.type eq TYPE_DEBIT) and
                (TransactionsTable.status eq STATUS_COMPLETED)
        }) {
            it[status] = STATUS_REFUNDED
        }
        if (transitioned == 0) return@transaction null

        val payment = TransactionsTable.selectAll()
            .where { TransactionsTable.id eq paymentId }
            .first()
        val accountId = payment[TransactionsTable.accountId]
        val amountCents = payment[TransactionsTable.amount]
        val now = OffsetDateTime.now()

        debitClearingAccount(amountCents, now)
        val newBalance = creditCustomerAccount(accountId, amountCents, now)
        val entryId = recordCompensatingEntry(paymentId, accountId, amountCents, key, reason, now)
        enqueueRefundOutbox(paymentId, entryId, accountId, amountCents, key, newBalance, reason, now, requestId)
        recordRefundAudit(paymentId, actor, now)

        val result = RefundResultDto(
            paymentId = paymentId.toString(),
            refundJournalEntryId = entryId.toString(),
            accountId = accountId.toString(),
            amountCents = amountCents,
            newBalanceCents = newBalance,
            status = STATUS_REFUNDED,
        )
        RefundOutcome.Refunded(result = result, replayed = false)
    }

    private fun findExistingRefund(key: String, paymentId: UUID, reason: String?): RefundOutcome? {
        val entry = JournalEntriesTable.selectAll()
            .where { JournalEntriesTable.idempotencyKey eq key }
            .firstOrNull() ?: return null

        val matchesRefund = entry[JournalEntriesTable.entryType] == JournalEntryType.REFUND.name &&
            entry[JournalEntriesTable.transactionId] == paymentId &&
            entry[JournalEntriesTable.description] == refundDescription(paymentId, reason)
        if (!matchesRefund) {
            return RefundOutcome.Conflict("Idempotency key '$key' already used for a different ledger entry")
        }

        val payment = TransactionsTable.selectAll()
            .where { TransactionsTable.id eq paymentId }
            .first()
        val accountId = payment[TransactionsTable.accountId]
        val balance = AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .first()[AccountsTable.balance]

        val result = RefundResultDto(
            paymentId = paymentId.toString(),
            refundJournalEntryId = entry[JournalEntriesTable.id].toString(),
            accountId = accountId.toString(),
            amountCents = payment[TransactionsTable.amount],
            newBalanceCents = balance,
            status = payment[TransactionsTable.status],
        )
        return RefundOutcome.Refunded(result = result, replayed = true)
    }

    private fun resolveNonRefundableOutcome(paymentId: UUID, key: String, reason: String?): RefundOutcome {
        val payment = TransactionsTable.selectAll()
            .where { TransactionsTable.id eq paymentId }
            .firstOrNull() ?: return RefundOutcome.NotFound

        val type = payment[TransactionsTable.type]
        if (type != TYPE_DEBIT) {
            return RefundOutcome.Conflict("Transaction type '$type' is not refundable")
        }
        val status = payment[TransactionsTable.status]
        if (status == STATUS_REFUNDED) {
            findExistingRefund(key, paymentId, reason)?.let { return it }
            return RefundOutcome.Conflict("Payment has already been refunded")
        }
        return RefundOutcome.Conflict("Payment status '$status' is not refundable")
    }

    private fun debitClearingAccount(amountCents: Long, now: OffsetDateTime) {
        val updated = AccountsTable.update({
            (AccountsTable.id eq SystemAccounts.MERCHANT_CLEARING_ID) and
                (AccountsTable.balance greaterEq amountCents)
        }) {
            it[balance] = AccountsTable.balance - amountCents
            it[updatedAt] = now
        }
        if (updated == 0) {
            throw ClearingBalanceException("Insufficient merchant clearing balance to refund payment")
        }
    }

    private fun creditCustomerAccount(accountId: UUID, amountCents: Long, now: OffsetDateTime): Long {
        val updated = AccountsTable.update({ AccountsTable.id eq accountId }) {
            it[balance] = AccountsTable.balance + amountCents
            it[updatedAt] = now
        }
        if (updated == 0) {
            throw IllegalStateException("Customer account not found for payment refund")
        }
        return AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .first()[AccountsTable.balance]
    }

    private fun recordCompensatingEntry(
        paymentId: UUID,
        accountId: UUID,
        amountCents: Long,
        key: String,
        reason: String?,
        now: OffsetDateTime,
    ): UUID {
        val description = refundDescription(paymentId, reason)
        return ledger.recordEntryInTransaction(
            JournalEntryDraft(
                transactionId = paymentId,
                idempotencyKey = key,
                entryType = JournalEntryType.REFUND,
                description = description,
                lines = listOf(
                    LedgerLineSpec(SystemAccounts.MERCHANT_CLEARING_ID, LedgerDirection.DEBIT, amountCents),
                    LedgerLineSpec(accountId, LedgerDirection.CREDIT, amountCents),
                ),
            ),
            now = now,
        )
    }

    private fun enqueueRefundOutbox(
        paymentId: UUID,
        entryId: UUID,
        accountId: UUID,
        amountCents: Long,
        key: String,
        newBalance: Long,
        reason: String?,
        now: OffsetDateTime,
        requestId: String?,
    ) {
        val payload = PaymentRefundedPayload(
            paymentId = paymentId.toString(),
            refundJournalEntryId = entryId.toString(),
            accountId = accountId.toString(),
            amountCents = amountCents,
            idempotencyKey = key,
            newBalanceCents = newBalance,
            reason = reason,
            occurredAtIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            requestId = requestId,
        )
        outbox.enqueueInTransaction(
            OutboxDraft(
                aggregateType = "payment",
                aggregateId = paymentId,
                eventType = EVENT_PAYMENT_REFUNDED,
                payload = Json.encodeToString(PaymentRefundedPayload.serializer(), payload),
            ),
            now = now,
        )
    }

    private fun recordRefundAudit(paymentId: UUID, actor: String, now: OffsetDateTime) {
        AuditEventsTable.insert {
            it[AuditEventsTable.id] = UUID.randomUUID()
            it[AuditEventsTable.actor] = actor
            it[AuditEventsTable.action] = EVENT_PAYMENT_REFUNDED
            it[AuditEventsTable.entityType] = "payment"
            it[AuditEventsTable.entityId] = paymentId
            it[AuditEventsTable.createdAt] = now
        }
    }

    private fun refundDescription(paymentId: UUID, reason: String?): String =
        if (reason != null) "Refund for payment $paymentId: $reason" else "Refund for payment $paymentId"

    private fun resolveKey(headerKey: String?, request: RefundRequestDto?): String? =
        headerKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: request?.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }

    private fun recordAndReturn(outcome: RefundOutcome): RefundOutcome {
        val metric = when (outcome) {
            is RefundOutcome.Refunded ->
                if (outcome.replayed) RefundOutcomeMetric.IDEMPOTENT else RefundOutcomeMetric.ACCEPTED
            RefundOutcome.NotFound -> RefundOutcomeMetric.NOT_FOUND
            is RefundOutcome.Conflict -> RefundOutcomeMetric.CONFLICT
            is RefundOutcome.Invalid -> RefundOutcomeMetric.INVALID
        }
        metrics?.recordRefundOutcome(metric)
        return outcome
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
}
