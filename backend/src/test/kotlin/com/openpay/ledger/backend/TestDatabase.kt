package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.DatabaseFactory
import com.openpay.ledger.backend.repo.SystemAccounts
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

internal object TestDatabase {
    private const val ENV_JDBC_URL = "OPENPAY_TEST_JDBC_URL"
    private const val ENV_JDBC_USER = "OPENPAY_TEST_JDBC_USER"
    private const val ENV_JDBC_PASSWORD = "OPENPAY_TEST_JDBC_PASSWORD"
    private const val EXTERNAL_POOL_SIZE = 24
    private const val RESET_PG_CHILDREN_SQL =
        "TRUNCATE TABLE ledger_lines, journal_entries, outbox_events, audit_events, transactions"

    @Volatile
    private var externalDb: Database? = null

    @Volatile
    private var externalIsPostgreSql: Boolean = false
    private val initializedTables = mutableSetOf<String>()

    fun isExternalPostgreSql(): Boolean =
        DatabaseFactory.isPostgreSqlUrl(System.getenv(ENV_JDBC_URL)?.trim().orEmpty())

    @Synchronized
    fun connectAndReset(h2Prefix: String, vararg tables: Table): Database {
        val jdbcUrl = System.getenv(ENV_JDBC_URL)?.trim().orEmpty()
        return if (jdbcUrl.isNotEmpty()) {
            connectExternalAndTruncate(jdbcUrl, tables)
        } else {
            connectH2InMemory(h2Prefix, tables)
        }
    }

    private fun connectExternalAndTruncate(jdbcUrl: String, tables: Array<out Table>): Database {
        val db = externalDb ?: initializeExternalDatabase(jdbcUrl).also { externalDb = it }
        TransactionManager.defaultDatabase = db

        transaction(db) {
            if (externalIsPostgreSql) {
                resetPostgreSqlPreservingFlywayAndSystemAccounts()
            } else {
                val missing = tables.filterNot { it.tableName in initializedTables }
                if (missing.isNotEmpty()) {
                    SchemaUtils.create(*missing.toTypedArray())
                    initializedTables.addAll(missing.map { it.tableName })
                }
                if (tables.isNotEmpty()) {
                    val names = tables.joinToString(", ") { it.tableName }
                    exec("TRUNCATE TABLE $names CASCADE")
                }
            }
        }
        return db
    }

    private fun org.jetbrains.exposed.sql.Transaction.resetPostgreSqlPreservingFlywayAndSystemAccounts() {
        val systemIds = "'${SystemAccounts.TREASURY_ID}', '${SystemAccounts.MERCHANT_CLEARING_ID}'"
        exec(RESET_PG_CHILDREN_SQL)
        exec("DELETE FROM accounts WHERE id NOT IN ($systemIds)")
        exec("UPDATE accounts SET balance = 0, status = 'ACTIVE' WHERE id IN ($systemIds)")
    }

    private fun initializeExternalDatabase(jdbcUrl: String): Database {
        val config = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            System.getenv(ENV_JDBC_USER)?.let { username = it }
            System.getenv(ENV_JDBC_PASSWORD)?.let { password = it }
            maximumPoolSize = EXTERNAL_POOL_SIZE
        }
        val dataSource = HikariDataSource(config)
        val isPg = DatabaseFactory.isPostgreSqlUrl(jdbcUrl)
        val (product, version) = try {
            dataSource.connection.use { conn ->
                val meta = conn.metaData
                meta.databaseProductName to meta.databaseProductVersion
            }
        } catch (ex: Throwable) {
            dataSource.close()
            throw ex
        }
        if (isPg && !product.contains("PostgreSQL", ignoreCase = true)) {
            dataSource.close()
            error("Expected PostgreSQL database for $jdbcUrl, but connected to $product $version")
        }
        if (isPg) {
            try {
                DatabaseFactory.migrateIfPostgreSql(dataSource, jdbcUrl)
            } catch (ex: Throwable) {
                dataSource.close()
                throw ex
            }
        }
        externalIsPostgreSql = isPg
        Runtime.getRuntime().addShutdownHook(Thread { dataSource.close() })
        val sanitizedUrl = jdbcUrl.substringBefore('?')
        println("[TestDatabase] mode=EXTERNAL product=$product version=$version flyway=$isPg url=$sanitizedUrl")
        return Database.connect(dataSource)
    }

    private fun connectH2InMemory(prefix: String, tables: Array<out Table>): Database {
        val dbName = "${prefix}_${UUID.randomUUID()}"
        val db = Database.connect(
            url = "jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver",
        )
        println("[TestDatabase] mode=H2_DEFAULT url=jdbc:h2:mem:$dbName")
        transaction(db) {
            SchemaUtils.create(*tables)
        }
        return db
    }
}
