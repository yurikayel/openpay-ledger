package com.openpay.ledger.backend.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.sql.Database

object DatabaseFactory {
    fun init() {
        val config = HikariConfig().apply {
            jdbcUrl = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/openpay"
            username = System.getenv("DATABASE_USER") ?: "openpay"
            password = System.getenv("DATABASE_PASSWORD") ?: "openpay"
            maximumPoolSize = 5
        }
        Database.connect(HikariDataSource(config))
    }
}
