package com.openpay.ledger.data.local

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.AccountStatus
import com.openpay.ledger.domain.model.Transaction
import com.openpay.ledger.domain.model.TransactionType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomLocalStore(
    private val database: OpenPayDatabase,
) : LocalStore {
    private val accounts = database.accountDao()
    private val transactions = database.transactionDao()
    private val offlineQueue = database.offlineQueueDao()

    override fun observeAccount(accountId: String): Flow<Account?> =
        accounts.observe(accountId).map { it?.toDomain() }

    override suspend fun saveAccount(account: Account) {
        accounts.upsert(account.toEntity())
    }

    override fun observeTransactions(accountId: String): Flow<List<Transaction>> =
        transactions.observeByAccount(accountId).map { list -> list.map { it.toDomain() } }

    override suspend fun saveTransactions(accountId: String, items: List<Transaction>) {
        transactions.upsertAll(items.map { it.toEntity() })
    }

    override suspend fun loadOfflineQueueSnapshot(): String? =
        offlineQueue.load(QUEUE_SNAPSHOT_ID)

    override suspend fun saveOfflineQueueSnapshot(snapshotJson: String) {
        offlineQueue.upsert(OfflineQueueSnapshotEntity(id = QUEUE_SNAPSHOT_ID, payloadJson = snapshotJson))
    }

    private companion object {
        const val QUEUE_SNAPSHOT_ID = "default"
    }
}

private fun AccountEntity.toDomain() = Account(
    id = id,
    ownerName = ownerName,
    email = email,
    balanceCents = balanceCents,
    currency = currency,
    status = AccountStatus.valueOf(status),
)

private fun Account.toEntity() = AccountEntity(
    id = id,
    ownerName = ownerName,
    email = email,
    balanceCents = balanceCents,
    currency = currency,
    status = status.name,
)

private fun TransactionEntity.toDomain() = Transaction(
    id = id,
    accountId = accountId,
    type = TransactionType.valueOf(type),
    amountCents = amountCents,
    counterparty = counterparty,
    createdAtIso = createdAtIso,
)

private fun Transaction.toEntity() = TransactionEntity(
    id = id,
    accountId = accountId,
    type = type.name,
    amountCents = amountCents,
    counterparty = counterparty,
    createdAtIso = createdAtIso,
)
