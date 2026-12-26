package com.openpay.ledger.backend.webhook

import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

data class RetryPolicy(
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    val maxAttempts: Int = 5,
) {
    init {
        require(baseDelayMs > 0) { "baseDelayMs must be positive" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must be >= baseDelayMs" }
        require(maxAttempts > 0) { "maxAttempts must be positive" }
    }

    /** Deterministic jitter-free exponential backoff: baseDelay * 2^(attempt - 1), capped at maxDelay. */
    fun delayMillis(attempt: Int): Long {
        require(attempt >= 1) { "attempt must be >= 1" }
        var delay = baseDelayMs
        repeat(attempt - 1) {
            if (delay >= maxDelayMs) return maxDelayMs
            delay = if (delay > maxDelayMs / 2) maxDelayMs else delay * 2
        }
        return delay.coerceAtMost(maxDelayMs)
    }

    fun nextAttemptAt(now: OffsetDateTime, attempt: Int): OffsetDateTime =
        now.plus(delayMillis(attempt), ChronoUnit.MILLIS)

    fun shouldDeadLetter(attemptsAfterFailure: Int, eventMaxAttempts: Int = maxAttempts): Boolean =
        attemptsAfterFailure >= eventMaxAttempts
}
