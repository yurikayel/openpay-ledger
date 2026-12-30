package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.security.RateLimitConfig
import com.openpay.ledger.backend.security.RateLimitHttp
import com.openpay.ledger.backend.security.RateLimitHttp.installRateLimiter
import com.openpay.ledger.backend.security.TokenBucketRateLimiter
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RateLimiterTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_rate_limit",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
    }

    @Test
    fun burstAllowanceUpToCapacityThenExhaustion() {
        val now = AtomicLong(1_000_000_000L)
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(requestsPerSecond = 2.0, burstCapacity = 3),
            clockNanos = now::get,
        )
        val d1 = limiter.check("10.0.0.1")
        val d2 = limiter.check("10.0.0.1")
        val d3 = limiter.check("10.0.0.1")
        val d4 = limiter.check("10.0.0.1")

        assertTrue(d1.allowed)
        assertEquals(2, d1.remaining)
        assertTrue(d2.allowed)
        assertEquals(1, d2.remaining)
        assertTrue(d3.allowed)
        assertEquals(0, d3.remaining)
        assertFalse(d4.allowed)
        assertEquals(3, d4.limit)
        assertEquals(0, d4.remaining)
        assertEquals(1L, d4.retryAfterSeconds)
    }

    @Test
    fun tokenRefillRecoversDeterministicallyWithInjectableClock() {
        val now = AtomicLong(0L)
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(requestsPerSecond = 2.0, burstCapacity = 2),
            clockNanos = now::get,
        )
        assertTrue(limiter.check("10.0.0.2").allowed)
        assertTrue(limiter.check("10.0.0.2").allowed)
        val denied = limiter.check("10.0.0.2")
        assertFalse(denied.allowed)
        assertEquals(1L, denied.retryAfterSeconds)

        now.addAndGet(400_000_000L) // +0.8 token (< 1)
        assertFalse(limiter.check("10.0.0.2").allowed)

        now.addAndGet(200_000_000L) // +0.4 token (total 1.2 >= 1)
        val allowed = limiter.check("10.0.0.2")
        assertTrue(allowed.allowed)
        assertEquals(0, allowed.remaining)

        now.addAndGet(10_000_000_000L) // capped at burst capacity 2
        val capped = limiter.check("10.0.0.2")
        assertTrue(capped.allowed)
        assertEquals(1, capped.remaining)
    }

    @Test
    fun perKeyIsolationKeepsBucketsIndependent() {
        val now = AtomicLong(0L)
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(requestsPerSecond = 1.0, burstCapacity = 1),
            clockNanos = now::get,
        )
        assertTrue(limiter.check("client-a").allowed)
        assertFalse(limiter.check("client-a").allowed)
        assertTrue(limiter.check("client-b").allowed)
        assertFalse(limiter.check("client-b").allowed)
    }

    @Test
    fun boundedBucketEvictionNeverExceedsMaxBucketsAndPrunesStale() {
        val now = AtomicLong(0L)
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(
                requestsPerSecond = 0.01,
                burstCapacity = 1,
                maxBuckets = 3,
                staleAfterNanos = 5_000_000_000L,
            ),
            clockNanos = now::get,
        )
        assertTrue(limiter.check("k1").allowed)
        now.addAndGet(1_000_000_000L)
        assertTrue(limiter.check("k2").allowed)
        now.addAndGet(1_000_000_000L)
        assertTrue(limiter.check("k3").allowed)
        assertEquals(3, limiter.bucketCount())

        // Touch k1 so k2 becomes least-recently-used before adding k4.
        now.addAndGet(1_000_000_000L)
        limiter.check("k1")
        assertTrue(limiter.check("k4").allowed)
        assertEquals(3, limiter.bucketCount())

        // k2 was evicted so it gets a fresh bucket; k3 is still present and empty.
        assertFalse(limiter.check("k3").allowed)
        assertTrue(limiter.check("k2").allowed)
        assertEquals(3, limiter.bucketCount())

        // Advance past stale window: stale entries are pruned before inserting k5.
        now.addAndGet(10_000_000_000L)
        assertTrue(limiter.check("k5").allowed)
        assertEquals(1, limiter.bucketCount())
    }

    @Test
    fun configFromEnvParsesDefaultsCustomAndDisabledValues() {
        val defaults = RateLimitConfig.fromEnv(emptyMap())
        assertEquals(RateLimitConfig.DEFAULT_RPS, defaults.requestsPerSecond)
        assertEquals(RateLimitConfig.DEFAULT_BURST, defaults.burstCapacity)
        assertTrue(defaults.enabled)

        val custom = RateLimitConfig.fromEnv(
            mapOf(
                RateLimitConfig.ENV_RATE_LIMIT_RPS to "25.5",
                RateLimitConfig.ENV_RATE_LIMIT_BURST to "50",
            ),
        )
        assertEquals(25.5, custom.requestsPerSecond)
        assertEquals(50, custom.burstCapacity)
        assertTrue(custom.enabled)

        val disabledRps = RateLimitConfig.fromEnv(mapOf(RateLimitConfig.ENV_RATE_LIMIT_RPS to "0"))
        assertFalse(disabledRps.enabled)

        val disabledBurst = RateLimitConfig.fromEnv(mapOf(RateLimitConfig.ENV_RATE_LIMIT_BURST to "-1"))
        assertFalse(disabledBurst.enabled)

        val invalid = RateLimitConfig.fromEnv(
            mapOf(
                RateLimitConfig.ENV_RATE_LIMIT_RPS to "NaN",
                RateLimitConfig.ENV_RATE_LIMIT_BURST to "abc",
            ),
        )
        assertEquals(RateLimitConfig.DEFAULT_RPS, invalid.requestsPerSecond)
        assertEquals(RateLimitConfig.DEFAULT_BURST, invalid.burstCapacity)
    }

    @Test
    fun sanitizeClientKeyAndPathFilteringEnforceSafetyBounds() {
        assertEquals("unknown", RateLimitHttp.sanitizeClientKey(null))
        assertEquals("unknown", RateLimitHttp.sanitizeClientKey("   "))
        assertEquals("unknown", RateLimitHttp.sanitizeClientKey("///???"))
        assertEquals("::1", RateLimitHttp.sanitizeClientKey("[::1]"))
        assertEquals("1.2.3.4foo", RateLimitHttp.sanitizeClientKey("1.2.3.4\r\nfoo"))
        assertEquals(RateLimitHttp.MAX_CLIENT_KEY_LENGTH, RateLimitHttp.sanitizeClientKey("a".repeat(200)).length)

        assertTrue(RateLimitHttp.shouldRateLimitPath("/api/v1"))
        assertTrue(RateLimitHttp.shouldRateLimitPath("/api/v1/accounts"))
        assertFalse(RateLimitHttp.shouldRateLimitPath("/api/v2/accounts"))
        assertFalse(RateLimitHttp.shouldRateLimitPath("/health/live"))
        assertFalse(RateLimitHttp.shouldRateLimitPath("/health/ready"))
        assertFalse(RateLimitHttp.shouldRateLimitPath("/metrics"))
    }

    @Test
    fun httpApiEnforces429WithHeadersRefillMetricAndHealthBypass() = testApplication {
        val now = AtomicLong(0L)
        val metrics = LedgerMetrics()
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(requestsPerSecond = 1.0, burstCapacity = 2),
            clockNanos = now::get,
        )
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                rateLimiter = limiter,
            )
        }

        val r1 = client.get("/api/v1/accounts")
        assertEquals(HttpStatusCode.OK, r1.status)
        assertEquals("2", r1.headers[RateLimitHttp.HEADER_LIMIT])
        assertEquals("1", r1.headers[RateLimitHttp.HEADER_REMAINING])

        val r2 = client.get("/api/v1/accounts")
        assertEquals(HttpStatusCode.OK, r2.status)
        assertEquals("0", r2.headers[RateLimitHttp.HEADER_REMAINING])

        val blocked = client.get("/api/v1/accounts")
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertEquals("2", blocked.headers[RateLimitHttp.HEADER_LIMIT])
        assertEquals("0", blocked.headers[RateLimitHttp.HEADER_REMAINING])
        assertEquals("1", blocked.headers[RateLimitHttp.HEADER_RETRY_AFTER])
        assertTrue(blocked.contentType()?.match(ContentType.Application.Json) == true)
        assertEquals(ApiError("Rate limit exceeded"), json.decodeFromString(ApiError.serializer(), blocked.bodyAsText()))

        // Operational endpoints must bypass rate limiting even when exhausted.
        assertEquals(HttpStatusCode.OK, client.get("/health/live").status)
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
        val metricsResp = client.get("/metrics")
        assertEquals(HttpStatusCode.OK, metricsResp.status)
        val scrape = metricsResp.bodyAsText()
        assertTrue(scrape.contains("openpay_rate_limit_rejected_total 1.0"), "Missing counter in:\n$scrape")

        // Advance clock by 1s to refill 1 token and confirm recovery.
        now.addAndGet(1_000_000_000L)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/accounts").status)
    }

    @Test
    fun pluginIsolatesKeysAndRecordsRejectedMetricViaMockK() = testApplication {
        val now = AtomicLong(0L)
        val metrics = mockk<LedgerMetrics>(relaxed = true)
        val limiter = TokenBucketRateLimiter(
            config = RateLimitConfig(requestsPerSecond = 1.0, burstCapacity = 1),
            clockNanos = now::get,
        )
        application {
            install(ContentNegotiation) { json() }
            installRateLimiter(
                limiter = limiter,
                metrics = metrics,
                clientKeyProvider = { it.request.headers["X-Test-Client"].orEmpty() },
            )
            routing {
                get("/api/v1/ping") { call.respondText("pong") }
            }
        }

        val okA = client.get("/api/v1/ping") { header("X-Test-Client", "alpha") }
        val rejectedA = client.get("/api/v1/ping") { header("X-Test-Client", "alpha") }
        val okB = client.get("/api/v1/ping") { header("X-Test-Client", "beta") }

        assertEquals(HttpStatusCode.OK, okA.status)
        assertEquals(HttpStatusCode.TooManyRequests, rejectedA.status)
        assertEquals(HttpStatusCode.OK, okB.status)
        verify(exactly = 1) { metrics.recordRateLimitRejected() }
    }
}
