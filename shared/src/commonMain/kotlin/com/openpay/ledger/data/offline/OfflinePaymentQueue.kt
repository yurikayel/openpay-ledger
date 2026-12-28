package com.openpay.ledger.data.offline

import com.openpay.ledger.domain.model.PaymentRequest
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class QueuedPaymentStatus {
    PENDING,
    DEAD_LETTER,
}

@Serializable
data class OfflineRetryPolicy(
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    val maxAttempts: Int = 5,
) {
    init {
        require(baseDelayMs > 0) { "baseDelayMs must be positive" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
    }

    /** Deterministic exponential backoff delay without jitter: baseDelay * 2^(attempt - 1), capped at maxDelay. */
    fun delayMillis(attempt: Int): Long {
        require(attempt >= 1) { "attempt must be >= 1" }
        var delay = baseDelayMs
        repeat(attempt - 1) {
            if (delay >= maxDelayMs) return maxDelayMs
            delay = if (delay > maxDelayMs / 2) maxDelayMs else delay * 2
        }
        return delay.coerceAtMost(maxDelayMs)
    }
}

@Serializable
data class QueuedPayment(
    val request: PaymentRequest,
    val enqueuedAtEpochMs: Long,
    val attemptCount: Int = 0,
    val nextRetryEpochMs: Long = enqueuedAtEpochMs,
    val status: QueuedPaymentStatus = QueuedPaymentStatus.PENDING,
    val lastError: String? = null,
)

@Serializable
data class OfflineQueueSnapshot(
    val items: List<QueuedPayment>,
)

/**
 * Pure Kotlin store-and-forward queue for offline payment replay across Android, Desktop, and Wasm.
 * Preserves FIFO order, deduplicates by idempotencyKey, applies deterministic exponential backoff,
 * and transitions exhausted items to DEAD_LETTER.
 *
 * Wiring status: wired into `PaymentRepositoryImpl` with snapshot persistence via `LocalStore`
 * (Room on Android/Desktop, in-memory fallback on Wasm).
 */
class OfflinePaymentQueue(
    private val retryPolicy: OfflineRetryPolicy = OfflineRetryPolicy(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val entries = LinkedHashMap<String, QueuedPayment>()

    fun enqueue(request: PaymentRequest, nowEpochMs: Long): Boolean {
        val key = request.idempotencyKey
        require(key.isNotBlank()) { "idempotencyKey must not be blank" }
        if (entries.containsKey(key)) return false
        entries[key] = QueuedPayment(request = request, enqueuedAtEpochMs = nowEpochMs)
        return true
    }

    fun enqueue(request: PaymentRequest, now: Instant): Boolean =
        enqueue(request, now.toEpochMilliseconds())

    fun nextReady(nowEpochMs: Long): QueuedPayment? =
        entries.values.firstOrNull { isReady(it, nowEpochMs) }

    fun readyBatch(nowEpochMs: Long, limit: Int = 20): List<QueuedPayment> {
        require(limit > 0) { "limit must be positive" }
        return entries.values
            .filter { isReady(it, nowEpochMs) }
            .take(limit)
    }

    fun dequeue(idempotencyKey: String): QueuedPayment? =
        entries.remove(idempotencyKey)

    fun markFailure(idempotencyKey: String, error: String, nowEpochMs: Long): QueuedPayment? {
        val current = entries[idempotencyKey] ?: return null
        if (current.status == QueuedPaymentStatus.DEAD_LETTER) return current
        val nextAttempts = current.attemptCount + 1
        val updated = if (nextAttempts >= retryPolicy.maxAttempts) {
            current.copy(
                attemptCount = nextAttempts,
                status = QueuedPaymentStatus.DEAD_LETTER,
                lastError = error,
            )
        } else {
            val nextRetry = nowEpochMs + retryPolicy.delayMillis(nextAttempts)
            current.copy(
                attemptCount = nextAttempts,
                nextRetryEpochMs = nextRetry,
                lastError = error,
            )
        }
        entries[idempotencyKey] = updated
        return updated
    }

    fun markDeadLetter(idempotencyKey: String, error: String): QueuedPayment? {
        val current = entries[idempotencyKey] ?: return null
        val updated = current.copy(status = QueuedPaymentStatus.DEAD_LETTER, lastError = error)
        entries[idempotencyKey] = updated
        return updated
    }

    fun retryDeadLetters(): Int = retryDeadLetters(nowEpochMs = 0L)

    fun retryDeadLetters(nowEpochMs: Long): Int {
        var retried = 0
        entries.entries.forEach { entry ->
            val item = entry.value
            if (item.status == QueuedPaymentStatus.DEAD_LETTER) {
                entry.setValue(
                    item.copy(
                        attemptCount = 0,
                        nextRetryEpochMs = nowEpochMs,
                        status = QueuedPaymentStatus.PENDING,
                        lastError = null,
                    ),
                )
                retried++
            }
        }
        return retried
    }

    fun discardDeadLetter(idempotencyKey: String): Boolean {
        val current = entries[idempotencyKey] ?: return false
        if (current.status != QueuedPaymentStatus.DEAD_LETTER) return false
        entries.remove(idempotencyKey)
        return true
    }

    fun pendingCount(): Int = entries.values.count { it.status == QueuedPaymentStatus.PENDING }

    fun deadLetterItems(): List<QueuedPayment> =
        entries.values.filter { it.status == QueuedPaymentStatus.DEAD_LETTER }

    fun allItems(): List<QueuedPayment> = entries.values.toList()

    fun exportJson(): String =
        json.encodeToString(OfflineQueueSnapshot.serializer(), OfflineQueueSnapshot(allItems()))

    fun importJson(payload: String) {
        val snapshot = json.decodeFromString(OfflineQueueSnapshot.serializer(), payload)
        entries.clear()
        snapshot.items.forEach { item ->
            entries[item.request.idempotencyKey] = item
        }
    }

    private fun isReady(item: QueuedPayment, nowEpochMs: Long): Boolean =
        item.status == QueuedPaymentStatus.PENDING && item.nextRetryEpochMs <= nowEpochMs
}
