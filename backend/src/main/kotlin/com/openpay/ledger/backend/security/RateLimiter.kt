package com.openpay.ledger.backend.security

import com.openpay.ledger.backend.ApiError
import com.openpay.ledger.backend.observability.LedgerMetrics
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.request.path
import io.ktor.server.response.respond
import org.slf4j.Logger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

data class RateLimitConfig(
    val requestsPerSecond: Double = DEFAULT_RPS,
    val burstCapacity: Int = DEFAULT_BURST,
    val maxBuckets: Int = DEFAULT_MAX_BUCKETS,
    val staleAfterNanos: Long = DEFAULT_STALE_AFTER_NANOS,
) {
    val enabled: Boolean
        get() = requestsPerSecond > 0.0 && burstCapacity > 0

    init {
        require(requestsPerSecond.isFinite()) { "requestsPerSecond must be finite" }
        require(maxBuckets >= 1) { "maxBuckets must be at least 1" }
        require(staleAfterNanos >= 0L) { "staleAfterNanos must be non-negative" }
    }

    fun logStartupPolicy(logger: Logger) {
        if (enabled) {
            logger.info(
                "API rate limiter enabled on /api/v1/* (rps={}, burst={}, maxBuckets={}).",
                requestsPerSecond,
                burstCapacity,
                maxBuckets,
            )
        } else {
            logger.warn(
                "API rate limiter disabled ({}={}, {}={}).",
                ENV_RATE_LIMIT_RPS,
                requestsPerSecond,
                ENV_RATE_LIMIT_BURST,
                burstCapacity,
            )
        }
    }

    companion object {
        const val ENV_RATE_LIMIT_RPS = "OPENPAY_RATE_LIMIT_RPS"
        const val ENV_RATE_LIMIT_BURST = "OPENPAY_RATE_LIMIT_BURST"
        const val DEFAULT_RPS = 100.0
        const val DEFAULT_BURST = 200
        const val DEFAULT_MAX_BUCKETS = 10_000
        const val DEFAULT_STALE_AFTER_NANOS = 600_000_000_000L

        fun fromEnv(env: Map<String, String> = System.getenv()): RateLimitConfig = RateLimitConfig(
            requestsPerSecond = parseFiniteDoubleOrDefault(env[ENV_RATE_LIMIT_RPS], DEFAULT_RPS),
            burstCapacity = env[ENV_RATE_LIMIT_BURST]?.trim()?.toIntOrNull() ?: DEFAULT_BURST,
        )

        private fun parseFiniteDoubleOrDefault(raw: String?, defaultValue: Double): Double =
            raw?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: defaultValue
    }
}

data class RateLimitDecision(
    val allowed: Boolean,
    val limit: Int,
    val remaining: Int,
    val retryAfterSeconds: Long,
)

/**
 * Thread-safe token-bucket rate limiter with bounded memory via stale pruning and LRU eviction.
 */
class TokenBucketRateLimiter(
    val config: RateLimitConfig = RateLimitConfig(),
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private class BucketState(
        var tokens: Double,
        var lastRefillNanos: Long,
        var lastSeenNanos: Long,
    )

    private val lock = Any()
    private val buckets = LinkedHashMap<String, BucketState>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    fun check(rawKey: String): RateLimitDecision {
        if (!config.enabled) {
            return RateLimitDecision(allowed = true, limit = 0, remaining = 0, retryAfterSeconds = 0L)
        }
        val key = RateLimitHttp.sanitizeClientKey(rawKey)
        val nowNanos = clockNanos()
        return synchronized(lock) {
            val bucket = getOrCreateBucketLocked(key, nowNanos)
            refillLocked(bucket, nowNanos)
            consumeTokenLocked(bucket)
        }
    }

    internal fun bucketCount(): Int = synchronized(lock) { buckets.size }

    private fun getOrCreateBucketLocked(key: String, nowNanos: Long): BucketState {
        buckets[key]?.let { return it }
        evictIfNeededLocked(nowNanos)
        val fresh = BucketState(
            tokens = config.burstCapacity.toDouble(),
            lastRefillNanos = nowNanos,
            lastSeenNanos = nowNanos,
        )
        buckets[key] = fresh
        return fresh
    }

    private fun evictIfNeededLocked(nowNanos: Long) {
        if (buckets.size < config.maxBuckets) return
        pruneStaleFromHeadLocked(nowNanos)
        val iterator = buckets.entries.iterator()
        while (buckets.size >= config.maxBuckets && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun pruneStaleFromHeadLocked(nowNanos: Long) {
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if ((nowNanos - entry.value.lastSeenNanos) < config.staleAfterNanos) break
            iterator.remove()
        }
    }

    private fun refillLocked(bucket: BucketState, nowNanos: Long) {
        val elapsedNanos = (nowNanos - bucket.lastRefillNanos).coerceAtLeast(0L)
        val refilledTokens = (elapsedNanos.toDouble() / NANOS_PER_SECOND) * config.requestsPerSecond
        bucket.tokens = min(config.burstCapacity.toDouble(), bucket.tokens + refilledTokens)
        bucket.lastRefillNanos = nowNanos
        bucket.lastSeenNanos = nowNanos
    }

    private fun consumeTokenLocked(bucket: BucketState): RateLimitDecision {
        val limit = config.burstCapacity
        if (bucket.tokens >= 1.0) {
            bucket.tokens -= 1.0
            return RateLimitDecision(
                allowed = true,
                limit = limit,
                remaining = floor(bucket.tokens).toInt().coerceAtLeast(0),
                retryAfterSeconds = 0L,
            )
        }
        return RateLimitDecision(
            allowed = false,
            limit = limit,
            remaining = 0,
            retryAfterSeconds = computeRetryAfterSeconds(bucket.tokens),
        )
    }

    private fun computeRetryAfterSeconds(tokens: Double): Long {
        val deficit = (1.0 - tokens).coerceAtLeast(0.0)
        return ceil(deficit / config.requestsPerSecond).toLong().coerceAtLeast(1L)
    }

    companion object {
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}

object RateLimitHttp {
    const val HEADER_LIMIT = "X-RateLimit-Limit"
    const val HEADER_REMAINING = "X-RateLimit-Remaining"
    const val HEADER_RETRY_AFTER = "Retry-After"
    const val UNKNOWN_CLIENT_KEY = "unknown"
    const val MAX_CLIENT_KEY_LENGTH = 64

    private val UNSAFE_KEY_CHARS = Regex("[^A-Za-z0-9.:_-]")

    fun shouldRateLimitPath(path: String): Boolean =
        path == "/api/v1" || path.startsWith("/api/v1/")

    fun sanitizeClientKey(raw: String?): String {
        val cleaned = raw?.trim()?.replace(UNSAFE_KEY_CHARS, "")?.takeIf { it.isNotEmpty() }
            ?: return UNKNOWN_CLIENT_KEY
        return if (cleaned.length <= MAX_CLIENT_KEY_LENGTH) {
            cleaned
        } else {
            cleaned.substring(0, MAX_CLIENT_KEY_LENGTH)
        }
    }

    fun Application.installRateLimiter(
        limiter: TokenBucketRateLimiter,
        metrics: LedgerMetrics,
        clientKeyProvider: (ApplicationCall) -> String = { it.request.local.remoteAddress },
    ) {
        if (!limiter.config.enabled) return
        val plugin = createApplicationPlugin("ApiRateLimiter") {
            onCall { call ->
                if (!shouldRateLimitPath(call.request.path())) return@onCall
                val decision = limiter.check(clientKeyProvider(call))
                call.response.headers.append(HEADER_LIMIT, decision.limit.toString())
                call.response.headers.append(HEADER_REMAINING, decision.remaining.toString())
                if (!decision.allowed) {
                    metrics.recordRateLimitRejected()
                    call.response.headers.append(HEADER_RETRY_AFTER, decision.retryAfterSeconds.toString())
                    call.respond(HttpStatusCode.TooManyRequests, ApiError("Rate limit exceeded"))
                }
            }
        }
        install(plugin)
    }
}
