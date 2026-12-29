package com.openpay.ledger.backend.cache

import com.openpay.ledger.backend.observability.BffCacheBackend
import com.openpay.ledger.backend.observability.BffCacheOp
import com.openpay.ledger.backend.observability.LedgerMetrics
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Low-level async command seam for Redis cache adapters (`GET` / `PSETEX` / `DEL`).
 */
interface RedisCommandRunner : AutoCloseable {
    suspend fun get(key: String): String?
    suspend fun psetex(key: String, ttlMs: Long, value: String)
    suspend fun del(key: String)
}

/**
 * Distributed [ResponseCache] backed by Redis (`GET` / `PSETEX` / `DEL`) via Lettuce.
 *
 * Values are wrapped in a versioned JSON envelope using `kotlinx.serialization`.
 * Every operation fails open on unreachable Redis, timeouts, or malformed JSON:
 * a concise warning is logged (never including credentials or raw URLs),
 * `openpay_bff_cache_errors_total{backend="redis",op="..."}` is incremented,
 * and callers continue serving live database data (`null` on `get`, no-op on `put`/`invalidate`).
 */
class RedisResponseCache(
    private val runner: RedisCommandRunner,
    private val metrics: LedgerMetrics? = null,
    private val json: Json = defaultJson,
) : ResponseCache, AutoCloseable {
    @Serializable
    private data class CacheEnvelope(
        val v: Int = 1,
        val payload: String,
    )

    companion object {
        const val DEFAULT_COMMAND_TIMEOUT_MS = 200L
        const val DEFAULT_CONNECT_RETRY_BACKOFF_MS = 5_000L

        private val logger = LoggerFactory.getLogger(RedisResponseCache::class.java)
        private val defaultJson = Json { ignoreUnknownKeys = true }

        fun fromUrl(
            redisUrl: String,
            metrics: LedgerMetrics? = null,
            commandTimeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
            connectRetryBackoffMs: Long = DEFAULT_CONNECT_RETRY_BACKOFF_MS,
        ): RedisResponseCache {
            val uri = parseRedisUri(redisUrl)
            val runner = LettuceCommandRunner(
                uri = uri,
                commandTimeoutMs = commandTimeoutMs,
                connectRetryBackoffMs = connectRetryBackoffMs,
            )
            return RedisResponseCache(runner = runner, metrics = metrics)
        }

        internal fun parseRedisUri(redisUrl: String): RedisURI {
            val trimmed = redisUrl.trim()
            require(trimmed.isNotEmpty()) { "REDIS_URL must not be blank" }
            return try {
                val uri = RedisURI.create(trimmed)
                require(!uri.host.isNullOrBlank()) { "REDIS_URL must include a host" }
                uri
            } catch (ex: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid REDIS_URL format (${ex::class.simpleName})")
            }
        }
    }

    override suspend fun get(key: String): String? = executeSafely(BffCacheOp.GET, null) {
        val raw = runner.get(key) ?: return@executeSafely null
        json.decodeFromString(CacheEnvelope.serializer(), raw).payload
    }

    override suspend fun put(key: String, value: String, ttlMs: Long) {
        if (ttlMs <= 0L) {
            invalidate(key)
            return
        }
        val encoded = json.encodeToString(CacheEnvelope.serializer(), CacheEnvelope(payload = value))
        executeSafely(BffCacheOp.PUT, Unit) {
            runner.psetex(key, ttlMs, encoded)
        }
    }

    override suspend fun invalidate(key: String) {
        executeSafely(BffCacheOp.INVALIDATE, Unit) {
            runner.del(key)
        }
    }

    override fun close() {
        try {
            runner.close()
        } catch (ex: Exception) {
            logger.warn("Redis cache close failed ({})", ex::class.simpleName)
        }
    }

    private suspend fun <T> executeSafely(op: BffCacheOp, fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (_: TimeoutCancellationException) {
        recordFailure(op, "timeout")
        fallback
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: SerializationException) {
        recordFailure(op, "malformed_json:${ex::class.simpleName}")
        fallback
    } catch (ex: Exception) {
        recordFailure(op, ex::class.simpleName ?: "Exception")
        fallback
    }

    private fun recordFailure(op: BffCacheOp, reason: String) {
        metrics?.recordBffCacheError(BffCacheBackend.REDIS, op)
        logger.warn("Redis cache {} failed ({}); failing open", op.tagValue, reason)
    }
}

internal class LettuceCommandRunner(
    private val uri: RedisURI,
    private val commandTimeoutMs: Long = RedisResponseCache.DEFAULT_COMMAND_TIMEOUT_MS,
    private val connectRetryBackoffMs: Long = RedisResponseCache.DEFAULT_CONNECT_RETRY_BACKOFF_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) : RedisCommandRunner {
    private val closed = AtomicBoolean(false)
    private val connectMutex = Mutex()
    private val client: RedisClient

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var lastConnectFailureMs: Long = Long.MIN_VALUE

    init {
        require(commandTimeoutMs > 0L) { "commandTimeoutMs must be > 0" }
        require(connectRetryBackoffMs >= 0L) { "connectRetryBackoffMs must be >= 0" }
        val timeout = Duration.ofMillis(commandTimeoutMs)
        uri.timeout = timeout
        client = RedisClient.create(uri).apply {
            options = buildClientOptions(timeout)
        }
    }

    override suspend fun get(key: String): String? = runWithTimeout {
        activeConnection().async().get(key).awaitValue()
    }

    override suspend fun psetex(key: String, ttlMs: Long, value: String) {
        runWithTimeout {
            activeConnection().async().psetex(key, ttlMs, value).awaitValue()
        }
    }

    override suspend fun del(key: String) {
        runWithTimeout {
            activeConnection().async().del(key).awaitValue()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val existing = connection
        connection = null
        existing?.close()
        client.shutdown(Duration.ZERO, Duration.ofMillis(250))
    }

    private suspend fun <T> runWithTimeout(block: suspend () -> T): T =
        withTimeout(commandTimeoutMs) { block() }

    private suspend fun activeConnection(): StatefulRedisConnection<String, String> {
        check(!closed.get()) { "Redis cache client is closed" }
        connection?.takeIf { it.isOpen }?.let { return it }
        return connectMutex.withLock {
            check(!closed.get()) { "Redis cache client is closed" }
            connection?.takeIf { it.isOpen }?.let { return@withLock it }
            enforceRetryBackoff()
            openConnectionLocked()
        }
    }

    private fun enforceRetryBackoff() {
        if (lastConnectFailureMs == Long.MIN_VALUE) return
        val elapsed = clock() - lastConnectFailureMs
        if (elapsed in 0 until connectRetryBackoffMs) {
            throw IllegalStateException("Redis reconnect backoff active")
        }
    }

    private suspend fun openConnectionLocked(): StatefulRedisConnection<String, String> = try {
        val opened = withContext(Dispatchers.IO) { client.connect() }
        if (closed.get()) {
            opened.close()
            throw IllegalStateException("Redis cache client is closed")
        }
        connection = opened
        lastConnectFailureMs = Long.MIN_VALUE
        opened
    } catch (ex: Exception) {
        lastConnectFailureMs = clock()
        throw ex
    }

    private fun buildClientOptions(timeout: Duration): ClientOptions = ClientOptions.builder()
        .autoReconnect(true)
        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
        .socketOptions(SocketOptions.builder().connectTimeout(timeout).build())
        .timeoutOptions(TimeoutOptions.enabled(timeout))
        .build()
}

private suspend fun <T> CompletionStage<T>.awaitValue(): T =
    suspendCancellableCoroutine { cont ->
        whenComplete { value, error ->
            if (!cont.isActive) return@whenComplete
            if (error != null) {
                cont.resumeWithException(error)
            } else {
                cont.resume(value)
            }
        }
    }
