package com.openpay.ledger.backend.webhook

import com.openpay.ledger.backend.model.OutboxEventDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.repo.OutboxRepository
import java.time.OffsetDateTime
import java.util.UUID

data class WebhookDeliveryResult(
    val success: Boolean,
    val statusCode: Int? = null,
    val errorMessage: String? = null,
)

data class DispatchSummary(
    val sent: Int,
    val retried: Int,
    val deadLettered: Int,
)

fun interface WebhookTransport {
    fun post(event: OutboxEventDto, signatureHeader: String): WebhookDeliveryResult
}

/**
 * Claims due outbox rows, signs payloads with HMAC-SHA256, and updates status/DLQ state.
 * Scheduled optionally by `OutboxWorker` when `OUTBOX_WORKER_ENABLED=true`.
 */
class WebhookDispatcher(
    private val outbox: OutboxRepository,
    private val transport: WebhookTransport,
    private val signingSecret: String,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    private val clock: () -> OffsetDateTime = { OffsetDateTime.now() },
    private val leaseSeconds: Long = OutboxRepository.DEFAULT_LEASE_SECONDS,
) {
    fun dispatchBatch(limit: Int = 50): DispatchSummary {
        val now = clock()
        val pending = outbox.claimPending(now = now, limit = limit, leaseSeconds = leaseSeconds)
        var sent = 0
        var retried = 0
        var deadLettered = 0

        for (event in pending) {
            when (dispatchOne(event, now)) {
                OutboxEventStatus.SENT -> sent++
                OutboxEventStatus.FAILED -> retried++
                OutboxEventStatus.DEAD_LETTER -> deadLettered++
                OutboxEventStatus.PENDING -> Unit
            }
        }
        return DispatchSummary(sent = sent, retried = retried, deadLettered = deadLettered)
    }

    private fun dispatchOne(event: OutboxEventDto, now: OffsetDateTime): OutboxEventStatus {
        val eventId = UUID.fromString(event.id)
        val signature = HmacSigner.sign(event.payload, signingSecret)
        val outcome = runCatching { transport.post(event, signature) }
            .getOrElse { error ->
                WebhookDeliveryResult(success = false, errorMessage = error.message ?: error::class.simpleName)
            }

        if (outcome.success) {
            outbox.markSent(eventId, now)
            return OutboxEventStatus.SENT
        }
        val reason = formatError(outcome)
        val attemptsAfterFailure = event.attempts + 1
        return if (retryPolicy.shouldDeadLetter(attemptsAfterFailure, event.maxAttempts)) {
            outbox.markDeadLetter(eventId, reason, now)
            OutboxEventStatus.DEAD_LETTER
        } else {
            val nextAttemptAt = retryPolicy.nextAttemptAt(now, attemptsAfterFailure)
            outbox.markFailed(eventId, reason, nextAttemptAt, now)
            OutboxEventStatus.FAILED
        }
    }

    private fun formatError(result: WebhookDeliveryResult): String {
        val codePart = result.statusCode?.let { "HTTP $it" }
        val messagePart = result.errorMessage?.takeIf { it.isNotBlank() }
        return listOfNotNull(codePart, messagePart).joinToString(": ").ifBlank { "Webhook delivery failed" }
    }
}
