package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AuditEventDto
import com.openpay.ledger.backend.model.TransactionDto
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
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
