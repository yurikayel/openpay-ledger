package com.openpay.ledger.data.local

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

actual fun openPayDatabaseBuilder(): RoomDatabase.Builder<OpenPayDatabase> =
    Room.databaseBuilder<OpenPayDatabase>(
        name = "openpay.db",
    ).setDriver(BundledSQLiteDriver())
