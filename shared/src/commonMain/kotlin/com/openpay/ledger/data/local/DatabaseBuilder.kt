package com.openpay.ledger.data.local

import androidx.room.Room
import androidx.room.RoomDatabase
import com.openpay.ledger.data.local.OpenPayDatabase

fun getRoomDatabase(builder: RoomDatabase.Builder<OpenPayDatabase>): OpenPayDatabase =
    builder.build()

expect fun openPayDatabaseBuilder(): RoomDatabase.Builder<OpenPayDatabase>
