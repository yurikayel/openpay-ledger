package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.webhook.HmacSigner
import com.openpay.ledger.backend.webhook.RetryPolicy
import com.openpay.ledger.backend.webhook.WebhookDeliveryResult
import com.openpay.ledger.backend.webhook.WebhookDispatcher
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebhookDispatcherTest {
    private val outbox = OutboxRepository()
    private val secret = "whsec_dispatcher_test"

    @BeforeTest
    fun setUpDatabase() {
        val dbName = "openpay_wh_${UUID.randomUUID()}"
        Database.connect(
            url = "jdbc:h2:mem:$dbName;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver",
        )
        transaction {
            SchemaUtils.create(OutboxEventsTable)
        }
    }

    @Test
    fun dispatchBatchMarksSentAndPassesValidHmacSignature() {
        val base = OffsetDateTime.parse("2026-01-01T10:00:00Z")
        val payload = """{"transactionId":"tx-1"}"""
        val id = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "payment.completed", payload), now = base)
        var capturedSignature = ""

        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = { _, sig ->
                capturedSignature = sig
                WebhookDeliveryResult(success = true, statusCode = 200)
            },
            signingSecret = secret,
            clock = { base },
        )

        val summary = dispatcher.dispatchBatch()
        assertEquals(1, summary.sent)
        assertEquals(0, summary.retried)
        assertEquals(0, summary.deadLettered)
        assertTrue(HmacSigner.verify(payload, secret, capturedSignature))

        val stored = outbox.findById(id)!!
        assertEquals(OutboxEventStatus.SENT, stored.status)
        assertNull(stored.lastError)
    }

    @Test
    fun dispatchBatchRetriesWithBackoffThenTransitionsToDeadLetter() {
        var now = OffsetDateTime.parse("2026-01-01T10:00:00Z")
        val policy = RetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 3)
        val draft = OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}", maxAttempts = 3)
        val id = outbox.enqueue(draft, now = now)
        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = { _, _ -> WebhookDeliveryResult(success = false, statusCode = 503, errorMessage = "Down") },
            signingSecret = secret,
            retryPolicy = policy,
            clock = { now },
        )

        assertEquals(1, dispatcher.dispatchBatch().retried)
        assertEquals(OutboxEventStatus.FAILED, outbox.findById(id)!!.status)
        assertEquals(1, outbox.findById(id)!!.attempts)
        assertEquals(0, dispatcher.dispatchBatch().retried) // Not yet due

        now = now.plusSeconds(1)
        assertEquals(1, dispatcher.dispatchBatch().retried)
        assertEquals(2, outbox.findById(id)!!.attempts)

        now = now.plusSeconds(2)
        assertEquals(1, dispatcher.dispatchBatch().deadLettered)
        val finalState = outbox.findById(id)!!
        assertEquals(OutboxEventStatus.DEAD_LETTER, finalState.status)
        assertEquals(3, finalState.attempts)
        assertEquals("HTTP 503: Down", finalState.lastError)
    }

    @Test
    fun dispatchBatchHandlesTransportExceptionAsFailure() {
        val now = OffsetDateTime.parse("2026-01-01T10:00:00Z")
        val draft = OutboxDraft("payment", UUID.randomUUID(), "payment.completed", "{}", maxAttempts = 1)
        val id = outbox.enqueue(draft, now = now)
        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = { _, _ -> error("Connection reset") },
            signingSecret = secret,
            retryPolicy = RetryPolicy(maxAttempts = 1),
            clock = { now },
        )

        val summary = dispatcher.dispatchBatch()
        assertEquals(1, summary.deadLettered)
        val stored = outbox.findById(id)!!
        assertEquals(OutboxEventStatus.DEAD_LETTER, stored.status)
        assertEquals("Connection reset", stored.lastError)
    }
}
