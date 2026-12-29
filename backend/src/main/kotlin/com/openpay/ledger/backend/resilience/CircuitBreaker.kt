package com.openpay.ledger.backend.resilience

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

class CircuitBreakerOpenException(
    val breakerName: String,
    message: String = "Circuit breaker '$breakerName' is OPEN",
) : RuntimeException(message)

/**
 * Pure-Kotlin Coroutines circuit breaker (`CLOSED -> OPEN -> HALF_OPEN -> CLOSED`).
 *
 * Uses a [Mutex] for coroutine-safe state transitions without pinning threads, and an
 * injected [clock] (epoch milliseconds) for deterministic testing.
 *
 * Cancellation semantics: [TimeoutCancellationException] thrown inside [block] counts as
 * a downstream failure, while external [CancellationException] releases any in-flight
 * `HALF_OPEN` probe without tripping the breaker.
 */
class CircuitBreaker(
    val name: String,
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val openDurationMs: Long = DEFAULT_OPEN_DURATION_MS,
    private val halfOpenSuccessThreshold: Int = DEFAULT_HALF_OPEN_SUCCESS_THRESHOLD,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 3
        const val DEFAULT_OPEN_DURATION_MS = 30_000L
        const val DEFAULT_HALF_OPEN_SUCCESS_THRESHOLD = 1
    }

    init {
        require(name.isNotBlank()) { "name must not be blank" }
        require(failureThreshold >= 1) { "failureThreshold must be >= 1" }
        require(openDurationMs >= 0L) { "openDurationMs must be >= 0" }
        require(halfOpenSuccessThreshold >= 1) { "halfOpenSuccessThreshold must be >= 1" }
    }

    private val mutex = Mutex()
    private var state: CircuitBreakerState = CircuitBreakerState.CLOSED
    private var consecutiveFailures: Int = 0
    private var halfOpenSuccesses: Int = 0
    private var openedAtMs: Long = 0L
    private var halfOpenProbeInFlight: Boolean = false

    suspend fun currentState(): CircuitBreakerState = mutex.withLock {
        refreshOpenToHalfOpenLocked()
        state
    }

    suspend fun <T> execute(block: suspend () -> T): T {
        val acquiredHalfOpenProbe = acquirePermit()
        var completed = false
        return try {
            val result = block()
            completed = true
            onSuccess()
            result
        } catch (ex: TimeoutCancellationException) {
            completed = true
            onFailure()
            throw ex
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            completed = true
            onFailure()
            throw ex
        } finally {
            if (!completed && acquiredHalfOpenProbe) {
                releaseHalfOpenProbe()
            }
        }
    }

    private suspend fun acquirePermit(): Boolean = mutex.withLock {
        refreshOpenToHalfOpenLocked()
        when (state) {
            CircuitBreakerState.CLOSED -> false
            CircuitBreakerState.OPEN -> throw CircuitBreakerOpenException(name)
            CircuitBreakerState.HALF_OPEN -> {
                if (halfOpenProbeInFlight) {
                    throw CircuitBreakerOpenException(
                        name,
                        "Circuit breaker '$name' is HALF_OPEN with probe in flight",
                    )
                }
                halfOpenProbeInFlight = true
                true
            }
        }
    }

    private suspend fun onSuccess() = mutex.withLock {
        when (state) {
            CircuitBreakerState.CLOSED -> consecutiveFailures = 0
            CircuitBreakerState.HALF_OPEN -> {
                halfOpenProbeInFlight = false
                halfOpenSuccesses++
                if (halfOpenSuccesses >= halfOpenSuccessThreshold) {
                    transitionToClosedLocked()
                }
            }
            CircuitBreakerState.OPEN -> Unit
        }
    }

    private suspend fun onFailure() = mutex.withLock {
        when (state) {
            CircuitBreakerState.CLOSED -> {
                consecutiveFailures++
                if (consecutiveFailures >= failureThreshold) {
                    transitionToOpenLocked()
                }
            }
            CircuitBreakerState.HALF_OPEN -> transitionToOpenLocked()
            CircuitBreakerState.OPEN -> Unit
        }
    }

    private suspend fun releaseHalfOpenProbe() = mutex.withLock {
        halfOpenProbeInFlight = false
    }

    private fun refreshOpenToHalfOpenLocked() {
        if (state == CircuitBreakerState.OPEN && clock() - openedAtMs >= openDurationMs) {
            state = CircuitBreakerState.HALF_OPEN
            halfOpenSuccesses = 0
            halfOpenProbeInFlight = false
        }
    }

    private fun transitionToOpenLocked() {
        state = CircuitBreakerState.OPEN
        openedAtMs = clock()
        consecutiveFailures = failureThreshold
        halfOpenSuccesses = 0
        halfOpenProbeInFlight = false
    }

    private fun transitionToClosedLocked() {
        state = CircuitBreakerState.CLOSED
        openedAtMs = 0L
        consecutiveFailures = 0
        halfOpenSuccesses = 0
        halfOpenProbeInFlight = false
    }
}
