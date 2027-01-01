package com.openpay.ledger.backend

import com.openpay.ledger.backend.resilience.CircuitBreaker
import com.openpay.ledger.backend.resilience.CircuitBreakerOpenException
import com.openpay.ledger.backend.resilience.CircuitBreakerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class CircuitBreakerTest {
    @Test
    fun circuitBreakerTransitionsClosedOpenHalfOpenClosedDeterministically() = runTest {
        val now = AtomicLong(1_000L)
        val breaker = CircuitBreaker(
            name = "test.cb",
            failureThreshold = 2,
            openDurationMs = 5_000L,
            halfOpenSuccessThreshold = 2,
            clock = { now.get() },
        )

        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())
        assertFailsWith<IllegalStateException> { breaker.execute { error("boom 1") } }
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())

        assertFailsWith<IllegalStateException> { breaker.execute { error("boom 2") } }
        assertEquals(CircuitBreakerState.OPEN, breaker.currentState())

        // Fast-fail while OPEN before cooldown expires.
        val callExecuted = AtomicBoolean(false)
        assertFailsWith<CircuitBreakerOpenException> {
            breaker.execute {
                callExecuted.set(true)
                "unreachable"
            }
        }
        assertFalse(callExecuted.get())

        // Advance past cooldown -> HALF_OPEN; failure immediately re-opens breaker.
        now.set(6_000L)
        assertEquals(CircuitBreakerState.HALF_OPEN, breaker.currentState())
        assertFailsWith<IllegalStateException> { breaker.execute { error("probe fail") } }
        assertEquals(CircuitBreakerState.OPEN, breaker.currentState())

        // Cooldown again -> two consecutive successes close breaker.
        now.set(11_000L)
        assertEquals("ok-1", breaker.execute { "ok-1" })
        assertEquals(CircuitBreakerState.HALF_OPEN, breaker.currentState())
        assertEquals("ok-2", breaker.execute { "ok-2" })
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())
    }

    @Test
    fun circuitBreakerCountsTimeoutAsFailureButIgnoresExternalCancellation() = runTest {
        val now = AtomicLong(0L)
        val breaker = CircuitBreaker(
            name = "test.cancel",
            failureThreshold = 1,
            openDurationMs = 1_000L,
            halfOpenSuccessThreshold = 1,
            clock = { now.get() },
        )

        // External CancellationException must NOT trip breaker.
        assertFailsWith<CancellationException> {
            breaker.execute { throw CancellationException("caller cancelled") }
        }
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())

        // TimeoutCancellationException MUST count as downstream failure.
        assertFailsWith<TimeoutCancellationException> {
            breaker.execute {
                withTimeout(10L) {
                    delay(100L)
                }
            }
        }
        assertEquals(CircuitBreakerState.OPEN, breaker.currentState())
    }

    @Test
    fun circuitBreakerRejectsConcurrentHalfOpenProbeAndReleasesOnCancel() = runTest {
        val now = AtomicLong(0L)
        val breaker = CircuitBreaker(
            name = "test.probe",
            failureThreshold = 1,
            openDurationMs = 500L,
            clock = { now.get() },
        )
        assertFailsWith<RuntimeException> { breaker.execute { throw RuntimeException("trip") } }
        now.set(600L)

        val probeStarted = CompletableDeferred<Unit>()
        val probeRelease = CompletableDeferred<Unit>()
        val firstProbe = async {
            breaker.execute {
                probeStarted.complete(Unit)
                probeRelease.await()
                throw CancellationException("probe cancelled")
            }
        }
        probeStarted.await()

        assertFailsWith<CircuitBreakerOpenException> {
            breaker.execute { "second" }
        }

        probeRelease.complete(Unit)
        assertFailsWith<CancellationException> { firstProbe.await() }
        // Probe slot released without re-opening or closing prematurely.
        assertEquals(CircuitBreakerState.HALF_OPEN, breaker.currentState())
        assertEquals("recovered", breaker.execute { "recovered" })
        assertEquals(CircuitBreakerState.CLOSED, breaker.currentState())
    }
}
