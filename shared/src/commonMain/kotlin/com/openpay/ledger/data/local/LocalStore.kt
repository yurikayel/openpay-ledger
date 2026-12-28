package com.openpay.ledger.data.local

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.Transaction
import kotlinx.coroutines.flow.Flow

interface LocalStore {
    fun observeAccount(accountId: String): Flow<Account?>
    suspend fun saveAccount(account: Account)
    fun observeTransactions(accountId: String): Flow<List<Transaction>>
    suspend fun saveTransactions(accountId: String, transactions: List<Transaction>)

    suspend fun loadOfflineQueueSnapshot(): String? = null
    suspend fun saveOfflineQueueSnapshot(snapshotJson: String) {}
}

expect fun createLocalStore(): LocalStore
