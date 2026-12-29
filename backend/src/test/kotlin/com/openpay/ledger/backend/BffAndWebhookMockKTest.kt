package com.openpay.ledger.backend

import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.cache.ResponseCache
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AccountJournalTotalsDto
import com.openpay.ledger.backend.model.AccountOutboxSummaryDto
import com.openpay.ledger.backend.model.AccountOverviewDto
import com.openpay.ledger.backend.model.OutboxEventDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.TransactionDto
import com.openpay.ledger.backend.observability.BffCacheOutcome
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.webhook.HmacSigner
import com.openpay.ledger.backend.webhook.RetryPolicy
import com.openpay.ledger.backend.webhook.WebhookDeliveryResult
import com.openpay.ledger.backend.webhook.WebhookDispatcher
import com.openpay.ledger.backend.webhook.WebhookTransport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BffAndWebhookMockKTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun bffAggregatesParallelSectionsAndCachesCompleteResponse() = runTest {
        val accountId = UUID.randomUUID()
        val account = sampleAccount(accountId)
        val totals = AccountJournalTotalsDto(debitTotalCents = 1_500L, creditTotalCents = 500L)
        val outboxSummary = AccountOutboxSummaryDto(
            totalEvents = 2L,
            pendingCount = 1L,
            failedCount = 0L,
            sentCount = 1L,
            deadLetterCount = 0L,
        )

        val cache = mockk<ResponseCache>()
        val fetchAccount = mockk<suspend (UUID) -> AccountDto?>()
        val fetchTx = mockk<suspend (UUID, Int) -> List<TransactionDto>>()
        val fetchJournal = mockk<suspend (UUID) -> AccountJournalTotalsDto>()
        val fetchOutbox = mockk<suspend (UUID) -> AccountOutboxSummaryDto>()
        val cachedPayloadSlot = slot<String>()

        coEvery { cache.get(AccountOverviewBff.cacheKey(accountId, 5)) } returns null
        coEvery { cache.put(AccountOverviewBff.cacheKey(accountId, 5), capture(cachedPayloadSlot), 5_000L) } returns Unit
        coEvery { fetchAccount(accountId) } returns account
        coEvery { fetchTx(accountId, 5) } returns emptyList()
        coEvery { fetchJournal(accountId) } returns totals
        coEvery { fetchOutbox(accountId) } returns outboxSummary

        val bff = AccountOverviewBff(
            fetchAccount = fetchAccount,
            fetchRecentTransactions = fetchTx,
            fetchJournalTotals = fetchJournal,
            fetchOutboxSummary = fetchOutbox,
            cache = cache,
            cacheTtlMs = 5_000L,
        )

        val result = assertNotNull(bff.getOverview(accountId, limit = 5))
        assertEquals(BffCacheOutcome.MISS, result.cacheOutcome)
        assertFalse(result.overview.partial)
        assertTrue(result.overview.degradedSections.isEmpty())
        assertEquals(totals, result.overview.journalTotals)
        assertEquals(outboxSummary, result.overview.outboxSummary)

        val storedOverview = json.decodeFromString(AccountOverviewDto.serializer(), cachedPayloadSlot.captured)
        assertEquals(result.overview, storedOverview)

        coVerify(exactly = 1) { fetchAccount(accountId) }
        coVerify(exactly = 1) { fetchTx(accountId, 5) }
        coVerify(exactly = 1) { fetchJournal(accountId) }
        coVerify(exactly = 1) { fetchOutbox(accountId) }
        coVerify(exactly = 1) { cache.put(AccountOverviewBff.cacheKey(accountId, 5), any(), 5_000L) }
    }

    @Test
    fun bffReturnsCachedOverviewWithoutCallingDownstreams() = runTest {
        val accountId = UUID.randomUUID()
        val cachedDto = AccountOverviewDto(
            account = sampleAccount(accountId),
            recentTransactions = emptyList(),
            journalTotals = AccountJournalTotalsDto(debitTotalCents = 100L, creditTotalCents = 200L),
            outboxSummary = AccountOutboxSummaryDto(1L, 0L, 0L, 1L, 0L),
            partial = false,
            degradedSections = emptyList(),
            limit = 10,
        )
        val encoded = json.encodeToString(AccountOverviewDto.serializer(), cachedDto)

        val cache = mockk<ResponseCache>()
        val fetchAccount = mockk<suspend (UUID) -> AccountDto?>()
        val fetchTx = mockk<suspend (UUID, Int) -> List<TransactionDto>>()
        val fetchJournal = mockk<suspend (UUID) -> AccountJournalTotalsDto>()
        val fetchOutbox = mockk<suspend (UUID) -> AccountOutboxSummaryDto>()

        coEvery { cache.get(AccountOverviewBff.cacheKey(accountId, 10)) } returns encoded

        val bff = AccountOverviewBff(
            fetchAccount = fetchAccount,
            fetchRecentTransactions = fetchTx,
            fetchJournalTotals = fetchJournal,
            fetchOutboxSummary = fetchOutbox,
            cache = cache,
        )

        val result = assertNotNull(bff.getOverview(accountId, limit = 10))
        assertEquals(BffCacheOutcome.HIT, result.cacheOutcome)
        assertEquals(cachedDto, result.overview)

        coVerify(exactly = 0) { fetchAccount(any()) }
        coVerify(exactly = 0) { fetchTx(any(), any()) }
        coVerify(exactly = 0) { fetchJournal(any()) }
        coVerify(exactly = 0) { fetchOutbox(any()) }
    }

    @Test
    fun bffDegradesFailedSectionAndSkipsCachePutOnPartialResponse() = runTest {
        val accountId = UUID.randomUUID()
        val cache = mockk<ResponseCache>()
        val fetchAccount = mockk<suspend (UUID) -> AccountDto?>()
        val fetchTx = mockk<suspend (UUID, Int) -> List<TransactionDto>>()
        val fetchJournal = mockk<suspend (UUID) -> AccountJournalTotalsDto>()
        val fetchOutbox = mockk<suspend (UUID) -> AccountOutboxSummaryDto>()

        coEvery { cache.get(any()) } returns null
        coEvery { fetchAccount(accountId) } returns sampleAccount(accountId)
        coEvery { fetchTx(accountId, 10) } returns emptyList()
        coEvery { fetchJournal(accountId) } throws IllegalStateException("ledger read timeout")
        coEvery { fetchOutbox(accountId) } returns AccountOutboxSummaryDto(0L, 0L, 0L, 0L, 0L)

        val bff = AccountOverviewBff(
            fetchAccount = fetchAccount,
            fetchRecentTransactions = fetchTx,
            fetchJournalTotals = fetchJournal,
            fetchOutboxSummary = fetchOutbox,
            cache = cache,
        )

        val result = assertNotNull(bff.getOverview(accountId))
        assertEquals(BffCacheOutcome.MISS, result.cacheOutcome)
        assertTrue(result.overview.partial)
        assertEquals(listOf("journal"), result.overview.degradedSections)
        assertNull(result.overview.journalTotals)
        assertNotNull(result.overview.outboxSummary)

        coVerify(exactly = 0) { cache.put(any(), any(), any()) }
    }

    @Test
    fun webhookDispatcherSignsPayloadWithHmacAndMarksSent() {
        val now = OffsetDateTime.parse("2026-06-01T12:00:00Z")
        val eventId = UUID.randomUUID()
        val payload = """{"event":"payment.completed","amountCents":2500}"""
        val secret = "whsec_mockk_test"
        val event = sampleOutboxEvent(eventId, payload, attempts = 0, maxAttempts = 3)

        val outbox = mockk<OutboxRepository>()
        val transport = mockk<WebhookTransport>()
        val signatureSlot = slot<String>()

        every { outbox.claimPending(now = now, limit = 50, leaseSeconds = 30L) } returns listOf(event)
        every { transport.post(event, capture(signatureSlot)) } returns WebhookDeliveryResult(success = true, statusCode = 200)
        every { outbox.markSent(eventId, now) } returns true

        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = transport,
            signingSecret = secret,
            clock = { now },
        )

        val summary = dispatcher.dispatchBatch()
        assertEquals(1, summary.sent)
        assertEquals(0, summary.retried)
        assertEquals(0, summary.deadLettered)
        assertTrue(HmacSigner.verify(payload, secret, signatureSlot.captured))

        verify(exactly = 1) { outbox.markSent(eventId, now) }
        verify(exactly = 0) { outbox.markFailed(any(), any(), any(), any()) }
        verify(exactly = 0) { outbox.markDeadLetter(any(), any(), any()) }
    }

    @Test
    fun webhookDispatcherSchedulesRetryWithExponentialBackoff() {
        val now = OffsetDateTime.parse("2026-06-01T12:00:00Z")
        val eventId = UUID.randomUUID()
        val event = sampleOutboxEvent(eventId, "{}", attempts = 1, maxAttempts = 3)

        val outbox = mockk<OutboxRepository>()
        val transport = mockk<WebhookTransport>()
        val nextAttemptSlot = slot<OffsetDateTime>()

        every { outbox.claimPending(now = now, limit = 50, leaseSeconds = 30L) } returns listOf(event)
        every { transport.post(event, any()) } returns WebhookDeliveryResult(
            success = false,
            statusCode = 503,
            errorMessage = "Upstream busy",
        )
        every { outbox.markFailed(eventId, "HTTP 503: Upstream busy", capture(nextAttemptSlot), now) } returns true

        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = transport,
            signingSecret = "whsec_mockk_retry",
            retryPolicy = RetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 10_000L, maxAttempts = 3),
            clock = { now },
        )

        val summary = dispatcher.dispatchBatch()
        assertEquals(0, summary.sent)
        assertEquals(1, summary.retried)
        assertEquals(0, summary.deadLettered)
        // attemptsAfterFailure = 2 -> baseDelay * 2^(2 - 1) = 2000 ms
        assertEquals(now.plusSeconds(2), nextAttemptSlot.captured)

        verify(exactly = 1) { outbox.markFailed(eventId, "HTTP 503: Upstream busy", now.plusSeconds(2), now) }
        verify(exactly = 0) { outbox.markSent(any(), any()) }
        verify(exactly = 0) { outbox.markDeadLetter(any(), any(), any()) }
    }

    @Test
    fun webhookDispatcherTransitionsToDeadLetterOnFinalAttemptException() {
        val now = OffsetDateTime.parse("2026-06-01T12:00:00Z")
        val eventId = UUID.randomUUID()
        val event = sampleOutboxEvent(eventId, "{}", attempts = 2, maxAttempts = 3)

        val outbox = mockk<OutboxRepository>()
        val transport = mockk<WebhookTransport>()

        every { outbox.claimPending(now = now, limit = 50, leaseSeconds = 30L) } returns listOf(event)
        every { transport.post(event, any()) } throws IllegalStateException("Connection reset")
        every { outbox.markDeadLetter(eventId, "Connection reset", now) } returns true

        val dispatcher = WebhookDispatcher(
            outbox = outbox,
            transport = transport,
            signingSecret = "whsec_mockk_dlq",
            retryPolicy = RetryPolicy(maxAttempts = 3),
            clock = { now },
        )

        val summary = dispatcher.dispatchBatch()
        assertEquals(0, summary.sent)
        assertEquals(0, summary.retried)
        assertEquals(1, summary.deadLettered)

        verify(exactly = 1) { outbox.markDeadLetter(eventId, "Connection reset", now) }
        verify(exactly = 0) { outbox.markSent(any(), any()) }
        verify(exactly = 0) { outbox.markFailed(any(), any(), any(), any()) }
    }

    private fun sampleAccount(id: UUID) = AccountDto(
        id = id.toString(),
        ownerName = "Mock Holder",
        email = "mock@example.test",
        balanceCents = 10_000L,
        currency = "BRL",
        status = "ACTIVE",
    )

    private fun sampleOutboxEvent(
        id: UUID,
        payload: String,
        attempts: Int,
        maxAttempts: Int,
    ) = OutboxEventDto(
        id = id.toString(),
        aggregateType = "payment",
        aggregateId = UUID.randomUUID().toString(),
        eventType = "payment.completed",
        payload = payload,
        status = OutboxEventStatus.PENDING,
        attempts = attempts,
        maxAttempts = maxAttempts,
        nextAttemptAtIso = "2026-06-01T12:00:00Z",
        lastError = null,
        createdAtIso = "2026-06-01T11:59:00Z",
    )
}
