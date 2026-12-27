package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AuditEventDto
import com.openpay.ledger.backend.model.PaymentCompletedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.PaymentResultDto
import com.openpay.ledger.backend.model.TransactionDto
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.minus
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
    fun list(accountId: UUID): List<TransactionDto> = transaction {
        TransactionsTable
            .selectAll()
            .where { TransactionsTable.accountId eq accountId }
            .orderBy(TransactionsTable.createdAt to SortOrder.DESC)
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
) {
    private companion object {
        const val INSUFFICIENT_FUNDS = "Insufficient funds"
        const val UNIQUE_VIOLATION_SQL_STATE = "23505"
    }

    fun pay(request: PaymentRequestDto, headerKey: String?): PaymentResultDto {
        require(request.amountCents > 0) { "amountCents must be positive" }
        val key = headerKey?.takeIf { it.isNotBlank() } ?: request.idempotencyKey
        require(key.isNotBlank()) { "idempotencyKey must not be blank" }
        val accountId = UUID.fromString(request.accountId)

        return try {
            executePayment(accountId, request, key)
        } catch (ex: Throwable) {
            if (isUniqueConstraintViolation(ex) || ex.message == INSUFFICIENT_FUNDS) {
                transaction { findExistingPayment(key, accountId, request.amountCents) }
                    ?.let { return it }
            }
            throw ex
        }
    }

    private fun executePayment(
        accountId: UUID,
        request: PaymentRequestDto,
        key: String,
    ): PaymentResultDto = transaction {
        findExistingPayment(key, accountId, request.amountCents)?.let { return@transaction it }

        val now = OffsetDateTime.now()
        val newBalance = debitAccount(accountId, request.amountCents, now)
        val txId = insertDebitTransaction(accountId, request, key, now)
        enqueuePaymentOutbox(txId, request, key, newBalance, now)

        PaymentResultDto(transactionId = txId.toString(), newBalanceCents = newBalance)
    }

    private fun findExistingPayment(key: String, accountId: UUID, amountCents: Long): PaymentResultDto? {
        val existing = TransactionsTable
            .selectAll()
            .where { TransactionsTable.idempotencyKey eq key }
            .firstOrNull() ?: return null
        val existingAccountId = existing[TransactionsTable.accountId]
        val existingAmount = existing[TransactionsTable.amount]
        if (existingAccountId != accountId || existingAmount != amountCents) {
            throw IdempotencyConflictException(
                "Idempotency key '$key' already used with different payment parameters",
            )
        }
        val balance = AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .first()[AccountsTable.balance]
        return PaymentResultDto(
            transactionId = existing[TransactionsTable.id].toString(),
            newBalanceCents = balance,
        )
    }

    private fun debitAccount(accountId: UUID, amountCents: Long, now: OffsetDateTime): Long {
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
        return AccountsTable.selectAll()
            .where { AccountsTable.id eq accountId }
            .first()[AccountsTable.balance]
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

    private fun insertDebitTransaction(
        accountId: UUID,
        request: PaymentRequestDto,
        key: String,
        now: OffsetDateTime,
    ): UUID {
        val txId = UUID.randomUUID()
        TransactionsTable.insert {
            it[id] = txId
            it[TransactionsTable.accountId] = accountId
            it[type] = "DEBIT"
            it[amount] = request.amountCents
            it[counterparty] = request.counterparty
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
    ) {
        val eventPayload = PaymentCompletedPayload(
            transactionId = txId.toString(),
            accountId = request.accountId,
            amountCents = request.amountCents,
            counterparty = request.counterparty,
            idempotencyKey = key,
            newBalanceCents = newBalance,
            occurredAtIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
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
    fun list(): List<AuditEventDto> = transaction {
        AuditEventsTable.selectAll().orderBy(AuditEventsTable.createdAt to SortOrder.DESC).map { row ->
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
