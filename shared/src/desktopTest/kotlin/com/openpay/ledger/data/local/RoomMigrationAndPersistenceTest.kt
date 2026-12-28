package com.openpay.ledger.data.local

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.openpay.ledger.domain.model.AccountStatus
import com.openpay.ledger.domain.model.TransactionType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoomMigrationAndPersistenceTest {

    private fun openDatabase(dbFile: File): OpenPayDatabase =
        getRoomDatabase(
            Room.databaseBuilder<OpenPayDatabase>(name = dbFile.absolutePath)
                .setDriver(BundledSQLiteDriver()),
        )

    private fun withTempDbFile(block: suspend (File) -> Unit) = runTest {
        val dir = Files.createTempDirectory("openpay-room-migration-test").toFile()
        val dbFile = File(dir, "openpay.db")
        try {
            block(dbFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun seedVersion1Database(dbFile: File) {
        val connection = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `accounts` (" +
                    "`id` TEXT NOT NULL, " +
                    "`ownerName` TEXT NOT NULL, " +
                    "`email` TEXT NOT NULL, " +
                    "`balanceCents` INTEGER NOT NULL, " +
                    "`currency` TEXT NOT NULL, " +
                    "`status` TEXT NOT NULL, " +
                    "PRIMARY KEY(`id`))",
            )
            connection.execSQL(
                "CREATE TABLE IF NOT EXISTS `transactions` (" +
                    "`id` TEXT NOT NULL, " +
                    "`accountId` TEXT NOT NULL, " +
                    "`type` TEXT NOT NULL, " +
                    "`amountCents` INTEGER NOT NULL, " +
                    "`counterparty` TEXT, " +
                    "`createdAtIso` TEXT NOT NULL, " +
                    "PRIMARY KEY(`id`))",
            )
            connection.execSQL(
                "INSERT INTO `accounts` (`id`, `ownerName`, `email`, `balanceCents`, `currency`, `status`) " +
                    "VALUES ('acc-v1', 'Alice', 'alice@example.com', 12500, 'BRL', 'ACTIVE')",
            )
            connection.execSQL(
                "INSERT INTO `transactions` (`id`, `accountId`, `type`, `amountCents`, `counterparty`, `createdAtIso`) " +
                    "VALUES ('tx-v1', 'acc-v1', 'DEBIT', 2500, 'Bookstore', '2026-01-15T10:30:00Z')",
            )
            connection.execSQL("PRAGMA user_version = 1")
        } finally {
            connection.close()
        }
    }

    private fun tableExists(dbFile: File, tableName: String): Boolean {
        val connection = BundledSQLiteDriver().open(dbFile.absolutePath)
        return try {
            connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?").use { stmt ->
                stmt.bindText(1, tableName)
                stmt.step()
            }
        } finally {
            connection.close()
        }
    }

    @Test
    fun migration1To2PreservesV1RowsAndCreatesOfflineQueueSnapshotsTable() = withTempDbFile { dbFile ->
        seedVersion1Database(dbFile)

        val db = openDatabase(dbFile)
        try {
            val store = RoomLocalStore(db)
            val account = store.observeAccount("acc-v1").first()
            assertNotNull(account)
            assertEquals("acc-v1", account.id)
            assertEquals("Alice", account.ownerName)
            assertEquals("alice@example.com", account.email)
            assertEquals(12_500L, account.balanceCents)
            assertEquals("BRL", account.currency)
            assertEquals(AccountStatus.ACTIVE, account.status)

            val transactions = store.observeTransactions("acc-v1").first()
            assertEquals(1, transactions.size)
            val tx = transactions.single()
            assertEquals("tx-v1", tx.id)
            assertEquals("acc-v1", tx.accountId)
            assertEquals(TransactionType.DEBIT, tx.type)
            assertEquals(2_500L, tx.amountCents)
            assertEquals("Bookstore", tx.counterparty)
            assertEquals("2026-01-15T10:30:00Z", tx.createdAtIso)

            assertNull(store.loadOfflineQueueSnapshot())
        } finally {
            db.close()
        }

        assertTrue(tableExists(dbFile, "offline_queue_snapshots"))
    }

    @Test
    fun offlineQueueSnapshotRoundTripPersistsAndOverwritesAcrossReopen() = withTempDbFile { dbFile ->
        val firstSnapshot = """{"items":[{"request":{"idempotencyKey":"idem-1","amountCents":1500}}]}"""
        val updatedSnapshot = """{"items":[{"request":{"idempotencyKey":"idem-2","amountCents":3000}}]}"""

        val db1 = openDatabase(dbFile)
        try {
            val store = RoomLocalStore(db1)
            assertNull(store.loadOfflineQueueSnapshot())
            store.saveOfflineQueueSnapshot(firstSnapshot)
            assertEquals(firstSnapshot, store.loadOfflineQueueSnapshot())
        } finally {
            db1.close()
        }

        val db2 = openDatabase(dbFile)
        try {
            val store = RoomLocalStore(db2)
            assertEquals(firstSnapshot, store.loadOfflineQueueSnapshot())
            store.saveOfflineQueueSnapshot(updatedSnapshot)
            assertEquals(updatedSnapshot, store.loadOfflineQueueSnapshot())
        } finally {
            db2.close()
        }

        val db3 = openDatabase(dbFile)
        try {
            val store = RoomLocalStore(db3)
            assertEquals(updatedSnapshot, store.loadOfflineQueueSnapshot())
        } finally {
            db3.close()
        }
    }
}
