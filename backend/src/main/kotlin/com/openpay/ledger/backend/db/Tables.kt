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
    val idempotencyKey = text("idempotency_key").nullable()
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
