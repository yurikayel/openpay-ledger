package com.openpay.ledger.data.offline

import com.openpay.ledger.domain.model.PaymentRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflinePaymentQueueTest {
    private fun sampleRequest(key: String, amountCents: Long = 1_000L): PaymentRequest = PaymentRequest(
        accountId = "acc-1",
        amountCents = amountCents,
        counterparty = "Merchant",
        idempotencyKey = key,
    )

    @Test
    fun fifoReplayReturnsItemsInEnqueueOrder() {
        val queue = OfflinePaymentQueue()
        queue.enqueue(sampleRequest("k1"), nowEpochMs = 1_000L)
        queue.enqueue(sampleRequest("k2"), nowEpochMs = 1_001L)
        queue.enqueue(sampleRequest("k3"), nowEpochMs = 1_002L)

        val batch = queue.readyBatch(nowEpochMs = 2_000L, limit = 10)
        assertEquals(listOf("k1", "k2", "k3"), batch.map { it.request.idempotencyKey })
        assertEquals("k1", queue.nextReady(nowEpochMs = 2_000L)?.request?.idempotencyKey)
    }

    @Test
    fun enqueueDeduplicatesByIdempotencyKey() {
        val queue = OfflinePaymentQueue()
        assertTrue(queue.enqueue(sampleRequest("dup", amountCents = 500L), nowEpochMs = 100L))
        assertFalse(queue.enqueue(sampleRequest("dup", amountCents = 999L), nowEpochMs = 200L))

        assertEquals(1, queue.pendingCount())
        assertEquals(500L, queue.allItems().single().request.amountCents)
    }

    @Test
    fun markFailureAppliesDeterministicBackoffAndSkipsUntilReady() {
        val policy = OfflineRetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 8_000L, maxAttempts = 4)
        val queue = OfflinePaymentQueue(retryPolicy = policy)
        queue.enqueue(sampleRequest("k1"), nowEpochMs = 0L)
        queue.enqueue(sampleRequest("k2"), nowEpochMs = 1L)

        val failedOnce = queue.markFailure("k1", "timeout", nowEpochMs = 100L)!!
        assertEquals(1, failedOnce.attemptCount)
        assertEquals(1_100L, failedOnce.nextRetryEpochMs)
        assertEquals("k2", queue.nextReady(nowEpochMs = 500L)?.request?.idempotencyKey)

        val readyLater = queue.readyBatch(nowEpochMs = 1_100L, limit = 10)
        assertEquals(listOf("k1", "k2"), readyLater.map { it.request.idempotencyKey })
    }

    @Test
    fun markFailureTransitionsToDeadLetterAfterMaxAttempts() {
        val policy = OfflineRetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 3)
        val queue = OfflinePaymentQueue(retryPolicy = policy)
        queue.enqueue(sampleRequest("k1"), nowEpochMs = 0L)

        val first = queue.markFailure("k1", "503", nowEpochMs = 0L)!!
        assertEquals(QueuedPaymentStatus.PENDING, first.status)
        val second = queue.markFailure("k1", "503", nowEpochMs = 1_000L)!!
        assertEquals(QueuedPaymentStatus.PENDING, second.status)
        val third = queue.markFailure("k1", "503", nowEpochMs = 3_000L)!!

        assertEquals(QueuedPaymentStatus.DEAD_LETTER, third.status)
        assertEquals(3, third.attemptCount)
        assertEquals(0, queue.pendingCount())
        assertEquals(1, queue.deadLetterItems().size)
        assertNull(queue.nextReady(nowEpochMs = 999_999L))
    }

    @Test
    fun dequeueRemovesDeliveredItemAndSnapshotRoundTripsJson() {
        val queue = OfflinePaymentQueue()
        queue.enqueue(sampleRequest("k1"), nowEpochMs = 10L)
        queue.enqueue(sampleRequest("k2"), nowEpochMs = 20L)
        assertEquals("k1", queue.dequeue("k1")?.request?.idempotencyKey)

        val encoded = queue.exportJson()
        val restored = OfflinePaymentQueue()
        restored.importJson(encoded)
        assertEquals(listOf("k2"), restored.allItems().map { it.request.idempotencyKey })
    }

    @Test
    fun markDeadLetterExplicitlyMarksItem() {
        val queue = OfflinePaymentQueue()
        queue.enqueue(sampleRequest("k-perm"), nowEpochMs = 10L)

        val updated = queue.markDeadLetter("k-perm", "400 Account blocked")!!
        assertEquals(QueuedPaymentStatus.DEAD_LETTER, updated.status)
        assertEquals("400 Account blocked", updated.lastError)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun retryDeadLettersMovesOnlyDeadLettersToPendingAndResetsBackoff() {
        val policy = OfflineRetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 2)
        val queue = OfflinePaymentQueue(retryPolicy = policy)
        queue.enqueue(sampleRequest("k-dlq-1"), nowEpochMs = 10L)
        queue.enqueue(sampleRequest("k-pending"), nowEpochMs = 20L)

        queue.markFailure("k-dlq-1", "503", nowEpochMs = 10L)
        queue.markFailure("k-dlq-1", "503", nowEpochMs = 1_010L)
        queue.markFailure("k-pending", "timeout", nowEpochMs = 20L)

        val retriedCount = queue.retryDeadLetters()
        assertEquals(1, retriedCount)
        assertEquals(0, queue.retryDeadLetters())

        val items = queue.allItems()
        val requeued = items.first { it.request.idempotencyKey == "k-dlq-1" }
        val pending = items.first { it.request.idempotencyKey == "k-pending" }

        assertEquals(QueuedPaymentStatus.PENDING, requeued.status)
        assertEquals(0, requeued.attemptCount)
        assertEquals(0L, requeued.nextRetryEpochMs)
        assertNull(requeued.lastError)
        assertEquals(1, pending.attemptCount)
        assertEquals(1_020L, pending.nextRetryEpochMs)
        assertEquals(listOf("k-dlq-1"), queue.readyBatch(nowEpochMs = 500L).map { it.request.idempotencyKey })
        assertTrue(queue.deadLetterItems().isEmpty())
    }

    @Test
    fun discardDeadLetterRemovesOnlyMatchingDeadLetterEntry() {
        val queue = OfflinePaymentQueue()
        queue.enqueue(sampleRequest("k-pending"), nowEpochMs = 10L)
        queue.enqueue(sampleRequest("k-dlq"), nowEpochMs = 20L)
        queue.markDeadLetter("k-dlq", "400 blocked")

        assertFalse(queue.discardDeadLetter("missing"))
        assertFalse(queue.discardDeadLetter("k-pending"))
        assertTrue(queue.discardDeadLetter("k-dlq"))
        assertFalse(queue.discardDeadLetter("k-dlq"))

        assertEquals(listOf("k-pending"), queue.allItems().map { it.request.idempotencyKey })
        assertTrue(queue.deadLetterItems().isEmpty())
    }
}
