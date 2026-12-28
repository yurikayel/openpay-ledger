package com.openpay.ledger.backend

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

    @Volatile
    private var externalDb: Database? = null
    private val initializedTables = mutableSetOf<String>()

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
        return db
    }

    private fun initializeExternalDatabase(jdbcUrl: String): Database {
        val config = HikariConfig().apply {
            this.jdbcUrl = jdbcUrl
            System.getenv(ENV_JDBC_USER)?.let { username = it }
            System.getenv(ENV_JDBC_PASSWORD)?.let { password = it }
            maximumPoolSize = EXTERNAL_POOL_SIZE
        }
        val dataSource = HikariDataSource(config)
        val (product, version) = try {
            dataSource.connection.use { conn ->
                val meta = conn.metaData
                meta.databaseProductName to meta.databaseProductVersion
            }
        } catch (ex: Throwable) {
            dataSource.close()
            throw ex
        }
        if (jdbcUrl.startsWith("jdbc:postgresql:", ignoreCase = true) &&
            !product.contains("PostgreSQL", ignoreCase = true)
        ) {
            dataSource.close()
            error("Expected PostgreSQL database for $jdbcUrl, but connected to $product $version")
        }
        Runtime.getRuntime().addShutdownHook(Thread { dataSource.close() })
        val sanitizedUrl = jdbcUrl.substringBefore('?')
        println("[TestDatabase] mode=EXTERNAL product=$product version=$version url=$sanitizedUrl")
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
