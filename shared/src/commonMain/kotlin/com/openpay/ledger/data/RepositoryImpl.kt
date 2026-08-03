package com.openpay.ledger.data

import com.openpay.ledger.data.local.LocalStore
import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.PaymentRepository
import com.openpay.ledger.domain.repository.StatementRepository
import kotlinx.coroutines.flow.Flow
import me.tatarka.inject.annotations.Inject

class AccountRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val local: LocalStore,
) : AccountRepository {
    override fun observeAccount(accountId: String): Flow<Account?> =
        local.observeAccount(accountId)

    override suspend fun refreshAccount(accountId: String): Account {
        val remote = api.getAccount(accountId)
        local.saveAccount(remote)
        return remote
    }
}

class StatementRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val local: LocalStore,
) : StatementRepository {
    override fun observeStatement(accountId: String): Flow<List<Transaction>> =
        local.observeTransactions(accountId)

    override suspend fun refreshStatement(accountId: String) {
        val remote = api.getStatement(accountId)
        local.saveTransactions(accountId, remote)
    }
}

class PaymentRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val accounts: AccountRepository,
    private val statements: StatementRepository,
) : PaymentRepository {
    override suspend fun sendPayment(request: PaymentRequest): PaymentResult {
        val result = api.sendPayment(request)
        accounts.refreshAccount(request.accountId)
        statements.refreshStatement(request.accountId)
        return result
    }
}
