package com.openpay.ledger.backend.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory
import javax.sql.DataSource

object DatabaseFactory {
    private const val MIGRATIONS_LOCATION = "classpath:db/migration"
    private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

    fun init() {
        val url = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/openpay"
        val config = HikariConfig().apply {
            jdbcUrl = url
            username = System.getenv("DATABASE_USER") ?: "openpay"
            password = System.getenv("DATABASE_PASSWORD") ?: "openpay"
            maximumPoolSize = 5
        }
        val dataSource = HikariDataSource(config)
        migrateIfPostgreSql(dataSource, url)
        Database.connect(dataSource)
    }

    fun isPostgreSqlUrl(jdbcUrl: String): Boolean =
        jdbcUrl.startsWith("jdbc:postgresql:", ignoreCase = true)

    fun migrateIfPostgreSql(dataSource: DataSource, jdbcUrl: String) {
        if (!isPostgreSqlUrl(jdbcUrl)) {
            logger.info("Skipping Flyway migrations for non-PostgreSQL JDBC URL")
            return
        }
        val result = Flyway.configure()
            .dataSource(dataSource)
            .locations(MIGRATIONS_LOCATION)
            .load()
            .migrate()
        logger.info(
            "Flyway migration complete: executed={}, targetSchemaVersion={}",
            result.migrationsExecuted,
            result.targetSchemaVersion ?: "baseline",
        )
    }
}
