package com.openpay.ledger.data.local

actual fun createLocalStore(): LocalStore =
    RoomLocalStore(getRoomDatabase(openPayDatabaseBuilder()))
