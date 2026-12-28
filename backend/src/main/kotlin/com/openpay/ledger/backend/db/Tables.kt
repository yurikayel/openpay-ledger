package com.openpay.ledger.backend.db

import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.javatime.timestampWithTimeZone

object AccountsTable : Table("accounts") {
    val id = uuid("id")
    val ownerName = text("owner_name")
    val email = text("email")
    val balance = long("balance")
    val currency = text("currency")
    val status = text("status")
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object TransactionsTable : Table("transactions") {
    val id = uuid("id")
    val accountId = uuid("account_id").references(AccountsTable.id)
    val type = text("type")
    val amount = long("amount")
    val counterparty = text("counterparty").nullable()
    val idempotencyKey = text("idempotency_key").nullable().uniqueIndex("transactions_idempotency_key_key")
    val status = text("status")
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}

object AuditEventsTable : Table("audit_events") {
    val id = uuid("id")
    val actor = text("actor")
    val action = text("action")
    val entityType = text("entity_type")
    val entityId = uuid("entity_id").nullable()
    val payload = text("payload").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}

object OutboxEventsTable : Table("outbox_events") {
    val id = uuid("id")
    val aggregateType = text("aggregate_type")
    val aggregateId = uuid("aggregate_id")
    val eventType = text("event_type")
    val payload = text("payload")
    val status = text("status")
    val attempts = integer("attempts")
    val maxAttempts = integer("max_attempts")
    val nextAttemptAt = timestampWithTimeZone("next_attempt_at")
    val lastError = text("last_error").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
    override val primaryKey = PrimaryKey(id)
}

object JournalEntriesTable : Table("journal_entries") {
    val id = uuid("id")
    val transactionId = uuid("transaction_id").references(TransactionsTable.id).nullable()
    val idempotencyKey = text("idempotency_key").nullable().uniqueIndex("journal_entries_idempotency_key_key")
    val entryType = text("entry_type")
    val description = text("description")
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}

object LedgerLinesTable : Table("ledger_lines") {
    val id = uuid("id")
    val journalEntryId = uuid("journal_entry_id").references(JournalEntriesTable.id)
    val accountId = uuid("account_id").references(AccountsTable.id)
    val direction = text("direction")
    val amountCents = long("amount_cents")
    val createdAt = timestampWithTimeZone("created_at")
    override val primaryKey = PrimaryKey(id)
}
