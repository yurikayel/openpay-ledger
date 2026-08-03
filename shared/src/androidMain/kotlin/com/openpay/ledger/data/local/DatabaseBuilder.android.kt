package com.openpay.ledger.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase

private lateinit var appContext: Context

fun initDatabaseContext(context: Context) {
    appContext = context.applicationContext
}

actual fun openPayDatabaseBuilder(): RoomDatabase.Builder<OpenPayDatabase> =
    Room.databaseBuilder(
        context = appContext,
        klass = OpenPayDatabase::class.java,
        name = "openpay.db",
    )
