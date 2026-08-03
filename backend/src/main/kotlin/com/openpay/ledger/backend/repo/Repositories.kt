package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AuditEventDto
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.PaymentResultDto
import com.openpay.ledger.backend.model.TransactionDto
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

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

class PaymentRepository {
    fun pay(request: PaymentRequestDto, headerKey: String?): PaymentResultDto = transaction {
        val key = headerKey ?: request.idempotencyKey
        val existing = TransactionsTable
            .selectAll()
            .where { TransactionsTable.idempotencyKey eq key }
            .firstOrNull()
        if (existing != null) {
            val accountId = UUID.fromString(request.accountId)
            val balance = AccountsTable.selectAll().where { AccountsTable.id eq accountId }.first()[AccountsTable.balance]
            return@transaction PaymentResultDto(
                transactionId = existing[TransactionsTable.id].toString(),
                newBalanceCents = balance,
            )
        }

        val accountId = UUID.fromString(request.accountId)
        val account = AccountsTable.selectAll().where { AccountsTable.id eq accountId }.firstOrNull()
            ?: throw IllegalArgumentException("Account not found")
        if (account[AccountsTable.status] != "ACTIVE") {
            throw IllegalArgumentException("Account blocked")
        }
        if (account[AccountsTable.balance] < request.amountCents) {
            throw IllegalArgumentException("Insufficient funds")
        }

        val newBalance = account[AccountsTable.balance] - request.amountCents
        AccountsTable.update({ AccountsTable.id eq accountId }) {
            it[balance] = newBalance
            it[updatedAt] = OffsetDateTime.now()
        }

        val txId = UUID.randomUUID()
        TransactionsTable.insert {
            it[id] = txId
            it[TransactionsTable.accountId] = accountId
            it[type] = "DEBIT"
            it[amount] = request.amountCents
            it[counterparty] = request.counterparty
            it[idempotencyKey] = key
            it[status] = "COMPLETED"
            it[createdAt] = OffsetDateTime.now()
        }

        PaymentResultDto(transactionId = txId.toString(), newBalanceCents = newBalance)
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
