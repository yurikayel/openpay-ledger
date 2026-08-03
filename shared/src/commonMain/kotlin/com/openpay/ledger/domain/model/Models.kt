package com.openpay.ledger.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Account(
    val id: String,
    val ownerName: String,
    val email: String,
    val balanceCents: Long,
    val currency: String = "BRL",
    val status: AccountStatus = AccountStatus.ACTIVE,
)

@Serializable
enum class AccountStatus {
    ACTIVE,
    BLOCKED,
}

@Serializable
data class Transaction(
    val id: String,
    val accountId: String,
    val type: TransactionType,
    val amountCents: Long,
    val counterparty: String? = null,
    val createdAtIso: String,
)

@Serializable
enum class TransactionType {
    CREDIT,
    DEBIT,
    TRANSFER_OUT,
    TRANSFER_IN,
}

@Serializable
data class PaymentRequest(
    val accountId: String,
    val amountCents: Long,
    val counterparty: String,
    val idempotencyKey: String,
)

@Serializable
data class PaymentResult(
    val transactionId: String,
    val newBalanceCents: Long,
)
