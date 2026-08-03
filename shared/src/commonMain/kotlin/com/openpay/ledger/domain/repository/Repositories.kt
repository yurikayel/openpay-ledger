package com.openpay.ledger.domain.repository

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import kotlinx.coroutines.flow.Flow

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
}
