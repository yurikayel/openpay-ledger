package com.openpay.ledger.backend.model

import kotlinx.serialization.Serializable

@Serializable
data class AccountDto(
    val id: String,
    val ownerName: String,
    val email: String,
    val balanceCents: Long,
    val currency: String,
    val status: String,
)

@Serializable
data class TransactionDto(
    val id: String,
    val accountId: String,
    val type: String,
    val amountCents: Long,
    val counterparty: String? = null,
    val createdAtIso: String,
)

@Serializable
data class PaymentRequestDto(
    val accountId: String,
    val amountCents: Long,
    val counterparty: String,
    val idempotencyKey: String,
)

@Serializable
data class PaymentResultDto(
    val transactionId: String,
    val newBalanceCents: Long,
)

@Serializable
data class PaymentSummaryDto(
    val id: String,
    val accountId: String,
    val type: String,
    val amountCents: Long,
    val status: String,
    val counterparty: String? = null,
    val createdAt: String,
)

@Serializable
data class RefundRequestDto(
    val idempotencyKey: String? = null,
    val reason: String? = null,
)

@Serializable
data class RefundResultDto(
    val paymentId: String,
    val refundJournalEntryId: String,
    val accountId: String,
    val amountCents: Long,
    val newBalanceCents: Long,
    val status: String,
)

@Serializable
data class PaymentRefundedPayload(
    val paymentId: String,
    val refundJournalEntryId: String,
    val accountId: String,
    val amountCents: Long,
    val idempotencyKey: String,
    val newBalanceCents: Long,
    val reason: String? = null,
    val occurredAtIso: String,
    val requestId: String? = null,
)

@Serializable
data class AuditEventDto(
    val id: String,
    val actor: String,
    val action: String,
    val entityType: String,
    val entityId: String?,
    val createdAtIso: String,
)

@Serializable
data class BlockAccountRequest(val blocked: Boolean)

@Serializable
enum class OutboxEventStatus {
    PENDING,
    SENT,
    FAILED,
    DEAD_LETTER,
}

@Serializable
data class OutboxEventDto(
    val id: String,
    val aggregateType: String,
    val aggregateId: String,
    val eventType: String,
    val payload: String,
    val status: OutboxEventStatus,
    val attempts: Int,
    val maxAttempts: Int,
    val nextAttemptAtIso: String,
    val lastError: String? = null,
    val createdAtIso: String,
)

@Serializable
data class OutboxEventSummaryDto(
    val id: String,
    val aggregateType: String,
    val aggregateId: String,
    val eventType: String,
    val status: OutboxEventStatus,
    val attempts: Int,
    val maxAttempts: Int,
    val nextAttemptAtIso: String,
    val lastError: String? = null,
    val createdAtIso: String,
    val updatedAtIso: String,
)

@Serializable
data class OutboxEventListDto(
    val events: List<OutboxEventSummaryDto>,
    val statusFilter: OutboxEventStatus? = null,
    val limit: Int,
)

@Serializable
data class PaymentCompletedPayload(
    val transactionId: String,
    val accountId: String,
    val amountCents: Long,
    val counterparty: String,
    val idempotencyKey: String,
    val newBalanceCents: Long,
    val occurredAtIso: String,
    val requestId: String? = null,
)

@Serializable
enum class LedgerDirection {
    DEBIT,
    CREDIT,
}

@Serializable
enum class JournalEntryType {
    PAYMENT,
    CREDIT,
    ADJUSTMENT,
    REFUND,
}

@Serializable
data class LedgerLineDto(
    val id: String,
    val accountId: String,
    val direction: LedgerDirection,
    val amountCents: Long,
    val createdAtIso: String,
)

@Serializable
data class JournalEntryDto(
    val id: String,
    val transactionId: String? = null,
    val idempotencyKey: String? = null,
    val entryType: JournalEntryType,
    val description: String,
    val createdAtIso: String,
    val lines: List<LedgerLineDto>,
)

@Serializable
data class AccountJournalDto(
    val accountId: String,
    val debitTotalCents: Long,
    val creditTotalCents: Long,
    val entries: List<JournalEntryDto>,
)

@Serializable
data class HealthResponseDto(
    val status: String,
    val database: String,
)

@Serializable
data class LivenessResponseDto(
    val status: String,
)

@Serializable
data class AccountDiscrepancyDto(
    val accountId: String,
    val cachedBalanceCents: Long,
    val ledgerBalanceCents: Long,
    val deltaCents: Long,
)

@Serializable
data class ReconciliationReportDto(
    val balanced: Boolean,
    val checkedAccounts: Int,
    val discrepancies: List<AccountDiscrepancyDto>,
    val totalDebitCents: Long,
    val totalCreditCents: Long,
)

@Serializable
data class AccountJournalTotalsDto(
    val debitTotalCents: Long,
    val creditTotalCents: Long,
)

@Serializable
data class AccountOutboxSummaryDto(
    val totalEvents: Long,
    val pendingCount: Long,
    val failedCount: Long,
    val sentCount: Long,
    val deadLetterCount: Long,
)

@Serializable
data class AccountOverviewDto(
    val account: AccountDto,
    val recentTransactions: List<TransactionDto>,
    val journalTotals: AccountJournalTotalsDto? = null,
    val outboxSummary: AccountOutboxSummaryDto? = null,
    val partial: Boolean,
    val degradedSections: List<String>,
    val limit: Int,
)
