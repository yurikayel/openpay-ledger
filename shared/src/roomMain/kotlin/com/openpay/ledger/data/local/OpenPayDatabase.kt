package com.openpay.ledger.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val id: String,
    val ownerName: String,
    val email: String,
    val balanceCents: Long,
    val currency: String,
    val status: String,
)

@Entity(tableName = "transactions")
data class TransactionEntity(
    @PrimaryKey val id: String,
    val accountId: String,
    val type: String,
    val amountCents: Long,
    val counterparty: String?,
    val createdAtIso: String,
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts WHERE id = :id LIMIT 1")
    fun observe(id: String): Flow<AccountEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AccountEntity)
}

@Dao
interface TransactionDao {
    @Query("SELECT * FROM transactions WHERE accountId = :accountId ORDER BY createdAtIso DESC")
    fun observeByAccount(accountId: String): Flow<List<TransactionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<TransactionEntity>)
}

@Entity(tableName = "offline_queue_snapshots")
data class OfflineQueueSnapshotEntity(
    @PrimaryKey val id: String,
    val payloadJson: String,
)

@Dao
interface OfflineQueueDao {
    @Query("SELECT payloadJson FROM offline_queue_snapshots WHERE id = :id LIMIT 1")
    suspend fun load(id: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: OfflineQueueSnapshotEntity)
}

@Database(
    entities = [AccountEntity::class, TransactionEntity::class, OfflineQueueSnapshotEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class OpenPayDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun transactionDao(): TransactionDao
    abstract fun offlineQueueDao(): OfflineQueueDao
}
