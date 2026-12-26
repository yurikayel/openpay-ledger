package com.openpay.ledger.backend

import com.openpay.ledger.backend.webhook.RetryPolicy
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RetryPolicyTest {
    @Test
    fun delayMillisFollowsDeterministicExponentialBackoffWithCap() {
        val policy = RetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 5)
        assertEquals(1_000L, policy.delayMillis(1))
        assertEquals(2_000L, policy.delayMillis(2))
        assertEquals(4_000L, policy.delayMillis(3))
        assertEquals(8_000L, policy.delayMillis(4))
        assertEquals(10_000L, policy.delayMillis(5))
        assertEquals(10_000L, policy.delayMillis(6))
    }

    @Test
    fun delayMillisGuardsAgainstLargeAttemptOverflow() {
        val policy = RetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 60_000L, maxAttempts = 5)
        assertEquals(60_000L, policy.delayMillis(100))
    }

    @Test
    fun nextAttemptAtAddsComputedDelay() {
        val policy = RetryPolicy(baseDelayMs = 2_000L, maxDelayMs = 60_000L, maxAttempts = 3)
        val base = OffsetDateTime.parse("2026-01-01T00:00:00Z")
        assertEquals(base.plusSeconds(2), policy.nextAttemptAt(base, attempt = 1))
        assertEquals(base.plusSeconds(8), policy.nextAttemptAt(base, attempt = 3))
    }

    @Test
    fun shouldDeadLetterAtOrBeyondMaxAttempts() {
        val policy = RetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 3)
        assertFalse(policy.shouldDeadLetter(attemptsAfterFailure = 1))
        assertFalse(policy.shouldDeadLetter(attemptsAfterFailure = 2))
        assertTrue(policy.shouldDeadLetter(attemptsAfterFailure = 3))
        assertTrue(policy.shouldDeadLetter(attemptsAfterFailure = 4))
    }
}
