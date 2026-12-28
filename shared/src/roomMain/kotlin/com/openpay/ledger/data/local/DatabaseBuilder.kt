package com.openpay.ledger.data.local

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `offline_queue_snapshots` (`id` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )
    }
}

fun getRoomDatabase(builder: RoomDatabase.Builder<OpenPayDatabase>): OpenPayDatabase =
    builder
        .addMigrations(MIGRATION_1_2)
        .build()

expect fun openPayDatabaseBuilder(): RoomDatabase.Builder<OpenPayDatabase>
