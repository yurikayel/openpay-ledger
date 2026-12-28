package com.openpay.ledger.data.local

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.Transaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class MemoryLocalStore : LocalStore {
    private val accounts = MutableStateFlow<Map<String, Account>>(emptyMap())
    private val transactions = MutableStateFlow<Map<String, List<Transaction>>>(emptyMap())
    private var offlineQueueSnapshot: String? = null

    override fun observeAccount(accountId: String): Flow<Account?> =
        accounts.map { it[accountId] }

    override suspend fun saveAccount(account: Account) {
        accounts.value = accounts.value + (account.id to account)
    }

    override fun observeTransactions(accountId: String): Flow<List<Transaction>> =
        transactions.map { it[accountId].orEmpty() }

    override suspend fun saveTransactions(accountId: String, items: List<Transaction>) {
        transactions.value = transactions.value + (accountId to items)
    }

    override suspend fun loadOfflineQueueSnapshot(): String? = offlineQueueSnapshot

    override suspend fun saveOfflineQueueSnapshot(snapshotJson: String) {
        offlineQueueSnapshot = snapshotJson
    }
}

actual fun createLocalStore(): LocalStore = MemoryLocalStore()
