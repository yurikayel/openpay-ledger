package com.openpay.ledger.data

import com.openpay.ledger.data.local.LocalStore
import com.openpay.ledger.data.offline.OfflinePaymentQueue
import com.openpay.ledger.data.offline.QueuedPayment
import com.openpay.ledger.data.offline.QueuedPaymentStatus
import com.openpay.ledger.data.remote.HttpStatusException
import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.OfflineFlushSummary
import com.openpay.ledger.domain.repository.OfflineQueueState
import com.openpay.ledger.domain.repository.PaymentQueuedException
import com.openpay.ledger.domain.repository.PaymentRepository
import com.openpay.ledger.domain.repository.StatementRepository
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import me.tatarka.inject.annotations.Inject

class AccountRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val local: LocalStore,
) : AccountRepository {
    override fun observeAccount(accountId: String): Flow<Account?> =
        local.observeAccount(accountId)

    override suspend fun refreshAccount(accountId: String): Account {
        val remote = api.getAccount(accountId)
        local.saveAccount(remote)
        return remote
    }
}

class StatementRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val local: LocalStore,
) : StatementRepository {
    override fun observeStatement(accountId: String): Flow<List<Transaction>> =
        local.observeTransactions(accountId)

    override suspend fun refreshStatement(accountId: String) {
        val remote = api.getStatement(accountId)
        local.saveTransactions(accountId, remote)
    }
}

private enum class ReplayOutcome {
    SENT,
    RETRIED,
    DEAD_LETTER,
    SKIPPED_ACCEPTED,
}

class PaymentRepositoryImpl @Inject constructor(
    private val api: OpenPayApi,
    private val accounts: AccountRepository,
    private val statements: StatementRepository,
    private val local: LocalStore,
    private val queue: OfflinePaymentQueue,
) : PaymentRepository {
    private val mutex = Mutex()
    private val acceptedKeys = LinkedHashSet<String>()
    private val queueState = MutableStateFlow(OfflineQueueState())
    private var loaded = false

    override fun observeQueueState(): Flow<OfflineQueueState> = queueState.asStateFlow()

    override suspend fun sendPayment(request: PaymentRequest): PaymentResult {
        ensureLoaded()
        val result = try {
            api.sendPayment(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (isTransientPaymentError(e)) {
                enqueueIfUnaccepted(request, e)
                throw PaymentQueuedException(request.idempotencyKey, e)
            }
            throw e
        }
        markAccepted(request.idempotencyKey)
        refreshAccountAndStatement(request.accountId)
        return result
    }

    override suspend fun flushPending(limit: Int): OfflineFlushSummary =
        flushPending(nowEpochMs = Clock.System.now().toEpochMilliseconds(), limit = limit)

    override suspend fun retryDue(limit: Int): OfflineFlushSummary =
        flushPending(nowEpochMs = Clock.System.now().toEpochMilliseconds(), limit = limit)

    override suspend fun retryDeadLetters(): OfflineFlushSummary =
        retryDeadLetters(nowEpochMs = Clock.System.now().toEpochMilliseconds())

    suspend fun retryDeadLetters(nowEpochMs: Long): OfflineFlushSummary {
        val requeued = mutex.withLock {
            ensureLoadedLocked()
            val count = queue.retryDeadLetters(nowEpochMs)
            if (count > 0) persistAndPublishLocked()
            count
        }
        if (requeued == 0) return OfflineFlushSummary()
        return flushPending(nowEpochMs = nowEpochMs, limit = maxOf(20, requeued))
    }

    override suspend fun discardDeadLetter(idempotencyKey: String): Boolean = mutex.withLock {
        ensureLoadedLocked()
        if (!queue.discardDeadLetter(idempotencyKey)) return@withLock false
        persistAndPublishLocked()
        true
    }

    override suspend fun deadLetterKeys(): List<String> = mutex.withLock {
        ensureLoadedLocked()
        queue.deadLetterItems().map { it.request.idempotencyKey }
    }

    suspend fun flushPending(nowEpochMs: Long, limit: Int = 20): OfflineFlushSummary {
        ensureLoaded()
        val batch = mutex.withLock { queue.readyBatch(nowEpochMs, limit) }
        var sent = 0
        var retried = 0
        var deadLetter = 0
        var skipped = 0
        val accountsToRefresh = LinkedHashSet<String>()

        for (item in batch) {
            when (replayItem(item, nowEpochMs)) {
                ReplayOutcome.SENT -> {
                    sent++
                    accountsToRefresh.add(item.request.accountId)
                }
                ReplayOutcome.RETRIED -> retried++
                ReplayOutcome.DEAD_LETTER -> deadLetter++
                ReplayOutcome.SKIPPED_ACCEPTED -> skipped++
            }
        }
        accountsToRefresh.forEach { runCatching { refreshAccountAndStatement(it) } }
        return OfflineFlushSummary(sent, retried, deadLetter, skipped)
    }

    private suspend fun replayItem(item: QueuedPayment, nowEpochMs: Long): ReplayOutcome {
        val key = item.request.idempotencyKey
        if (dequeueIfAccepted(key)) return ReplayOutcome.SKIPPED_ACCEPTED
        return try {
            api.sendPayment(item.request)
            markAccepted(key)
            ReplayOutcome.SENT
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            recordReplayFailure(key, e, nowEpochMs)
        }
    }

    private suspend fun dequeueIfAccepted(key: String): Boolean = mutex.withLock {
        if (key !in acceptedKeys) return@withLock false
        if (queue.dequeue(key) != null) persistAndPublishLocked()
        true
    }

    private suspend fun enqueueIfUnaccepted(request: PaymentRequest, cause: Throwable) {
        val nowEpochMs = Clock.System.now().toEpochMilliseconds()
        mutex.withLock {
            if (request.idempotencyKey in acceptedKeys) throw cause
            queue.enqueue(request, nowEpochMs)
            persistAndPublishLocked()
        }
    }

    private suspend fun markAccepted(key: String) = mutex.withLock {
        acceptedKeys.add(key)
        if (queue.dequeue(key) != null) persistAndPublishLocked()
    }

    private suspend fun recordReplayFailure(
        key: String,
        error: Throwable,
        nowEpochMs: Long,
    ): ReplayOutcome = mutex.withLock {
        val message = error.message ?: "Payment replay failed"
        val updated = if (isTransientPaymentError(error)) {
            queue.markFailure(key, message, nowEpochMs)
        } else {
            queue.markDeadLetter(key, message)
        }
        persistAndPublishLocked()
        if (updated?.status == QueuedPaymentStatus.DEAD_LETTER) {
            ReplayOutcome.DEAD_LETTER
        } else {
            ReplayOutcome.RETRIED
        }
    }

    private suspend fun refreshAccountAndStatement(accountId: String) {
        accounts.refreshAccount(accountId)
        statements.refreshStatement(accountId)
    }

    private suspend fun ensureLoaded() = mutex.withLock {
        ensureLoadedLocked()
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val snapshot = local.loadOfflineQueueSnapshot()
        if (!snapshot.isNullOrBlank()) {
            queue.importJson(snapshot)
        }
        loaded = true
        publishCountsLocked()
    }

    private suspend fun persistAndPublishLocked() {
        local.saveOfflineQueueSnapshot(queue.exportJson())
        publishCountsLocked()
    }

    private fun publishCountsLocked() {
        queueState.value = OfflineQueueState(
            pendingCount = queue.pendingCount(),
            deadLetterCount = queue.deadLetterItems().size,
        )
    }
}

internal fun isTransientPaymentError(error: Throwable): Boolean = when (error) {
    is CancellationException -> false
    is HttpStatusException -> isTransientHttpStatus(error.statusCode)
    is ResponseException -> isTransientHttpStatus(error.response.status.value)
    is IllegalArgumentException -> false
    else -> true
}

private fun isTransientHttpStatus(statusCode: Int): Boolean =
    statusCode == HttpStatusCode.TooManyRequests.value || statusCode in 500..599
