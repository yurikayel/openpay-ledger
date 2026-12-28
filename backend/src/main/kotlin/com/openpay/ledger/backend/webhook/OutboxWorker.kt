package com.openpay.ledger.backend.webhook

import com.openpay.ledger.backend.repo.OutboxRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

data class OutboxWorkerConfig(
    val enabled: Boolean,
    val targetUrl: String = "",
    val signingSecret: String = "",
    val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    val leaseSeconds: Long = OutboxRepository.DEFAULT_LEASE_SECONDS,
) {
    init {
        require(pollIntervalMs > 0) { "OUTBOX_POLL_INTERVAL_MS must be positive" }
        require(batchSize > 0) { "OUTBOX_BATCH_SIZE must be positive" }
        require(leaseSeconds > 0) { "OUTBOX_LEASE_SECONDS must be positive" }
        if (enabled) {
            require(targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                "WEBHOOK_TARGET_URL must be an http(s) URL when OUTBOX_WORKER_ENABLED=true"
            }
            require(signingSecret.isNotBlank()) {
                "WEBHOOK_SIGNING_SECRET must not be blank when OUTBOX_WORKER_ENABLED=true"
            }
        }
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 5_000L
        const val DEFAULT_BATCH_SIZE = 50

        fun fromEnv(env: Map<String, String> = System.getenv()): OutboxWorkerConfig {
            val enabled = env["OUTBOX_WORKER_ENABLED"].equals("true", ignoreCase = true)
            return OutboxWorkerConfig(
                enabled = enabled,
                targetUrl = env["WEBHOOK_TARGET_URL"]?.trim().orEmpty(),
                signingSecret = env["WEBHOOK_SIGNING_SECRET"].orEmpty(),
                pollIntervalMs = env["OUTBOX_POLL_INTERVAL_MS"]?.toLongOrNull() ?: DEFAULT_POLL_INTERVAL_MS,
                batchSize = env["OUTBOX_BATCH_SIZE"]?.toIntOrNull() ?: DEFAULT_BATCH_SIZE,
                leaseSeconds = env["OUTBOX_LEASE_SECONDS"]?.toLongOrNull() ?: OutboxRepository.DEFAULT_LEASE_SECONDS,
            )
        }
    }
}

class OutboxWorker(
    private val dispatcher: WebhookDispatcher,
    private val pollIntervalMs: Long,
    private val batchSize: Int,
    private val onClose: () -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(OutboxWorker::class.java)
    private var job: Job? = null

    fun start(scope: CoroutineScope): Job {
        val launched = scope.launch(Dispatchers.IO) {
            logger.info("OutboxWorker started (interval={}ms, batchSize={})", pollIntervalMs, batchSize)
            while (isActive) {
                runCycle()
                delay(pollIntervalMs)
            }
        }
        job = launched
        return launched
    }

    fun stop() {
        job?.cancel()
        job = null
        onClose()
        logger.info("OutboxWorker stopped")
    }

    private fun runCycle() {
        try {
            val summary = dispatcher.dispatchBatch(limit = batchSize)
            if (summary.sent + summary.retried + summary.deadLettered > 0) {
                logger.info(
                    "Outbox batch dispatched: sent={}, retried={}, deadLettered={}",
                    summary.sent,
                    summary.retried,
                    summary.deadLettered,
                )
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Throwable) {
            logger.warn("Outbox dispatch cycle failed: {}", ex.message)
        }
    }
}
