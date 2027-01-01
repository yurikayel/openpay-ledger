package com.openpay.ledger.backend

import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.cache.RedisCommandRunner
import com.openpay.ledger.backend.cache.RedisResponseCache
import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountOverviewDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.lettuce.core.RedisClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.ServerSocket
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedisResponseCacheTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun failsOpenOnCommandErrorsAndMalformedJsonAndTracksMetrics() = runTest {
        val metrics = LedgerMetrics()
        val failAll = AtomicBoolean(true)
        var rawStoredValue: String? = null
        val runner = object : RedisCommandRunner {
            override suspend fun get(key: String): String? {
                if (failAll.get()) throw RuntimeException("connection refused")
                return rawStoredValue
            }

            override suspend fun psetex(key: String, ttlMs: Long, value: String) {
                if (failAll.get()) throw RuntimeException("connection refused")
                rawStoredValue = value
            }

            override suspend fun del(key: String) {
                if (failAll.get()) throw RuntimeException("connection refused")
                rawStoredValue = null
            }

            override fun close() = Unit
        }

        RedisResponseCache(runner = runner, metrics = metrics).use { cache ->
            assertNull(cache.get("k1"))
            cache.put("k1", """{"ok":true}""", ttlMs = 5_000L)
            cache.invalidate("k1")

            // Malformed JSON returned by Redis must fail open and increment get error metric.
            failAll.set(false)
            rawStoredValue = "{not-valid-json"
            assertNull(cache.get("k1"))
        }

        val scrape = metrics.scrape()
        assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="get"}""", "2.0")
        assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="put"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="invalidate"}""", "1.0")
    }

    @Test
    fun handlesTimeoutAsFailOpenAndRethrowsExternalCancellation() = runTest {
        val metrics = LedgerMetrics()
        val mode = ArrayDeque(listOf("timeout", "cancel"))
        val runner = object : RedisCommandRunner {
            override suspend fun get(key: String): String? = when (mode.removeFirst()) {
                "timeout" -> withTimeout(5L) {
                    delay(100L)
                    null
                }
                else -> throw CancellationException("caller cancelled")
            }

            override suspend fun psetex(key: String, ttlMs: Long, value: String) = Unit
            override suspend fun del(key: String) = Unit
            override fun close() = Unit
        }

        RedisResponseCache(runner = runner, metrics = metrics).use { cache ->
            assertNull(cache.get("timeout-key"))
            assertFailsWith<CancellationException> {
                cache.get("cancel-key")
            }
        }

        val scrape = metrics.scrape()
        assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="get"}""", "1.0")
    }

    @Test
    fun unreachableRedisPortFailsOpenWithoutCrashingBffEndpoint() = testApplication {
        val accountId = resetFailOpenDbAndInsertAccount()
        val metrics = LedgerMetrics()
        val outbox = OutboxRepository()
        val cache = createUnreachableRedisCache(metrics)
        val bff = AccountOverviewBff.create(
            accounts = AccountRepository(),
            statements = StatementRepository(),
            ledger = LedgerRepository(),
            outbox = outbox,
            cache = cache,
            metrics = metrics,
        )

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                accountOverviewBff = bff,
            )
        }

        try {
            val response = client.get("/api/v1/bff/accounts/$accountId/overview?limit=5")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("MISS", response.headers["X-Cache"])
            val dto = json.decodeFromString(AccountOverviewDto.serializer(), response.bodyAsText())
            assertFalse(dto.partial)
            assertEquals(accountId.toString(), dto.account.id)
            assertEquals(4_200L, dto.account.balanceCents)

            val scrape = metrics.scrape()
            assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="get"}""", "1.0")
            assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="put"}""", "1.0")
        } finally {
            cache.close()
        }
    }

    private fun resetFailOpenDbAndInsertAccount(): UUID {
        TestDatabase.connectAndReset(
            "openpay_redis_failopen",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        return insertAccount("Redis Fallback Holder", initialBalance = 4_200L)
    }

    private fun createUnreachableRedisCache(metrics: LedgerMetrics): RedisResponseCache =
        RedisResponseCache.fromUrl(
            redisUrl = "redis://127.0.0.1:${findUnusedLocalPort()}",
            metrics = metrics,
            commandTimeoutMs = 200L,
            connectRetryBackoffMs = 5_000L,
        )

    @Test
    fun parseRedisUriRejectsInvalidInputWithoutLeakingCredentials() {
        val secret = "ultra-secret-token-xyz"
        val error = assertFailsWith<IllegalArgumentException> {
            RedisResponseCache.fromUrl("not-redis://$secret@localhost:6379")
        }
        assertFalse(error.message.orEmpty().contains(secret))
    }

    @Test
    fun liveRedisSupportsPutGetShortTtlExpiryInvalidateAndMalformedFallback() = runBlocking {
        val redisUrl = System.getenv("OPENPAY_TEST_REDIS_URL")
        assumeTrue(
            !redisUrl.isNullOrBlank(),
            "Skipping live Redis integration test when OPENPAY_TEST_REDIS_URL is unset",
        )

        val metrics = LedgerMetrics()
        val keyPrefix = "openpay:test:${UUID.randomUUID()}"
        val key = "$keyPrefix:overview"
        val ttlKey = "$keyPrefix:ttl"
        val corruptKey = "$keyPrefix:corrupt"

        val rawClient = RedisClient.create(redisUrl!!)
        try {
            rawClient.connect().use { rawConn ->
                RedisResponseCache.fromUrl(redisUrl = redisUrl, metrics = metrics).use { cache ->
                    assertNull(cache.get(key))

                    val payload = """{"account":"demo","balanceCents":1234}"""
                    cache.put(key, payload, ttlMs = 10_000L)
                    assertEquals(payload, cache.get(key))

                    cache.invalidate(key)
                    assertNull(cache.get(key))

                    // Short TTL expiry via real Redis PSETEX.
                    cache.put(ttlKey, payload, ttlMs = 200L)
                    assertEquals(payload, cache.get(ttlKey))
                    delay(350L)
                    assertNull(cache.get(ttlKey))

                    // Non-positive TTL removes existing entry.
                    cache.put(key, payload, ttlMs = 10_000L)
                    cache.put(key, payload, ttlMs = 0L)
                    assertNull(cache.get(key))

                    // Malformed JSON written directly into Redis fails open cleanly.
                    rawConn.sync().setex(corruptKey, 10, "{corrupted")
                    assertNull(cache.get(corruptKey))
                    rawConn.sync().del(key, ttlKey, corruptKey)
                }
            }
        } finally {
            rawClient.shutdown()
        }

        val scrape = metrics.scrape()
        assertMetricValue(scrape, """openpay_bff_cache_errors_total{backend="redis",op="get"}""", "1.0")
    }

    private fun insertAccount(name: String, initialBalance: Long): UUID {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        transaction {
            AccountsTable.insert {
                it[AccountsTable.id] = id
                it[ownerName] = name
                it[email] = "redis-$id@example.test"
                it[balance] = initialBalance
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
        return id
    }

    private fun findUnusedLocalPort(): Int = ServerSocket(0).use { it.localPort }

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
