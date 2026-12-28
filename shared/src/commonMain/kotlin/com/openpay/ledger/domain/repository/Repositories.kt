package com.openpay.ledger.domain.repository

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

data class OfflineQueueState(
    val pendingCount: Int = 0,
    val deadLetterCount: Int = 0,
)

data class OfflineFlushSummary(
    val sentCount: Int = 0,
    val retriedCount: Int = 0,
    val deadLetterCount: Int = 0,
    val skippedAcceptedCount: Int = 0,
)

class PaymentQueuedException(
    val idempotencyKey: String,
    cause: Throwable,
) : Exception("Payment queued for retry (idempotencyKey=$idempotencyKey)", cause)

interface AccountRepository {
    suspend fun refreshAccount(accountId: String): Account
    fun observeAccount(accountId: String): Flow<Account?>
}

interface StatementRepository {
    fun observeStatement(accountId: String): Flow<List<Transaction>>
    suspend fun refreshStatement(accountId: String)
}

interface PaymentRepository {
    suspend fun sendPayment(request: PaymentRequest): PaymentResult
    fun observeQueueState(): Flow<OfflineQueueState> = flowOf(OfflineQueueState())
    suspend fun flushPending(limit: Int = 20): OfflineFlushSummary = OfflineFlushSummary()
    suspend fun retryDue(limit: Int = 20): OfflineFlushSummary = flushPending(limit)
    suspend fun retryDeadLetters(): OfflineFlushSummary = OfflineFlushSummary()
    suspend fun discardDeadLetter(idempotencyKey: String): Boolean = false
    suspend fun deadLetterKeys(): List<String> = emptyList()
}
