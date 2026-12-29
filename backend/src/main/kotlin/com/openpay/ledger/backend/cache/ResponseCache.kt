package com.openpay.ledger.backend.cache

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pluggable async-friendly cache seam storing serialized payloads (e.g. JSON strings).
 *
 * The default implementation is [InMemoryTtlCache]. A distributed adapter such as Redis
 * can implement this interface (`GET` / `SET PX` / `DEL`) without changing BFF callers.
 */
interface ResponseCache {
    suspend fun get(key: String): String?
    suspend fun put(key: String, value: String, ttlMs: Long)
    suspend fun invalidate(key: String)
}

/**
 * Bounded, TTL-aware in-memory LRU cache backed by an access-ordered [LinkedHashMap].
 *
 * Intended as a zero-dependency default for single-instance deployments and tests.
 * Multi-replica deployments should swap in a shared [ResponseCache] adapter (e.g. Redis).
 */
class InMemoryTtlCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) : ResponseCache {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
    }

    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    private data class CacheEntry(val value: String, val expiresAtMs: Long)

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)

    override suspend fun get(key: String): String? = mutex.withLock {
        val entry = entries[key] ?: return@withLock null
        if (clock() >= entry.expiresAtMs) {
            entries.remove(key)
            return@withLock null
        }
        entry.value
    }

    override suspend fun put(key: String, value: String, ttlMs: Long): Unit = mutex.withLock {
        if (ttlMs <= 0L) {
            entries.remove(key)
            return@withLock
        }
        val now = clock()
        if (entries.size >= maxEntries) {
            purgeExpiredLocked(now)
        }
        val expiresAt = if (Long.MAX_VALUE - now < ttlMs) Long.MAX_VALUE else now + ttlMs
        entries[key] = CacheEntry(value = value, expiresAtMs = expiresAt)
        evictOverflowLocked()
    }

    override suspend fun invalidate(key: String): Unit = mutex.withLock {
        entries.remove(key)
    }

    suspend fun size(): Int = mutex.withLock {
        purgeExpiredLocked(clock())
        entries.size
    }

    private fun purgeExpiredLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (now >= iterator.next().value.expiresAtMs) {
                iterator.remove()
            }
        }
    }

    private fun evictOverflowLocked() {
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }
}
