package com.openpay.ledger.backend

import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.cache.InMemoryTtlCache
import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.AccountJournalTotalsDto
import com.openpay.ledger.backend.model.AccountOutboxSummaryDto
import com.openpay.ledger.backend.model.AccountOverviewDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.resilience.CircuitBreaker
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BffOverviewTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private val ledger = LedgerRepository()
    private val accounts = AccountRepository()
    private val statements = StatementRepository()
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_bff_overview",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        accountId = insertAccount("BFF Holder", initialBalance = 10_000L)
    }

    @Test
    fun inMemoryTtlCacheSupportsHitMissExpiryLruEvictionAndInvalidate() = runTest {
        val now = AtomicLong(10_000L)
        val cache = InMemoryTtlCache(maxEntries = 2, clock = { now.get() })

        assertNull(cache.get("missing"))

        cache.put("a", "1", ttlMs = 1_000L)
        cache.put("b", "2", ttlMs = 1_000L)
        assertEquals("1", cache.get("a")) // touch "a" so "b" is LRU
        cache.put("c", "3", ttlMs = 1_000L) // evicts "b"

        assertEquals("1", cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals("3", cache.get("c"))
        assertEquals(2, cache.size())

        now.set(11_000L)
        assertNull(cache.get("a"))
        assertEquals(0, cache.size())

        cache.put("x", "9", ttlMs = 500L)
        assertEquals("9", cache.get("x"))
        cache.invalidate("x")
        assertNull(cache.get("x"))

        cache.put("y", "10", ttlMs = 500L)
        cache.put("y", "11", ttlMs = 0L)
        assertNull(cache.get("y"))
    }

    @Test
    fun bffEndpointAggregatesAccountDataAndCachesCompleteResponses() = testApplication {
        seedPaymentsAndDeadLetter()
        val metrics = LedgerMetrics()
        val bff = AccountOverviewBff.create(
            accounts = accounts,
            statements = statements,
            ledger = ledger,
            outbox = outbox,
            cache = InMemoryTtlCache(clock = { 1_000L }),
            metrics = metrics,
        )
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                accountOverviewBff = bff,
            )
        }

        val firstResp = client.get("/api/v1/bff/accounts/$accountId/overview?limit=1")
        assertEquals(HttpStatusCode.OK, firstResp.status)
        assertEquals("MISS", firstResp.headers["X-Cache"])
        assertEquals("private, max-age=5", firstResp.headers[HttpHeaders.CacheControl])

        val overview = json.decodeFromString(AccountOverviewDto.serializer(), firstResp.bodyAsText())
        assertAggregatedOverview(overview)

        val cachedResp = client.get("/api/v1/bff/accounts/$accountId/overview?limit=1")
        assertEquals(HttpStatusCode.OK, cachedResp.status)
        assertEquals("HIT", cachedResp.headers["X-Cache"])
        assertEquals("private, max-age=5", cachedResp.headers[HttpHeaders.CacheControl])
        assertEquals(overview, json.decodeFromString(AccountOverviewDto.serializer(), cachedResp.bodyAsText()))

        val scrape = metrics.scrape()
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="miss",partial="false"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="hit",partial="false"}""", "1.0")
    }

    @Test
    fun bffEndpointDegradesGracefullyWithoutCachingPartialResponsesAndRecordsMetrics() = testApplication {
        val failJournal = AtomicBoolean(true)
        val slowStatement = AtomicBoolean(true)
        val outboxCalls = AtomicInteger(0)
        val metrics = LedgerMetrics()
        val cache = InMemoryTtlCache()
        val bff = buildControlledBff(failJournal, slowStatement, outboxCalls, cache, metrics)

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                metrics = metrics,
                accountOverviewBff = bff,
            )
        }

        val partialResp = client.get("/api/v1/bff/accounts/$accountId/overview")
        assertEquals(HttpStatusCode.OK, partialResp.status)
        assertEquals("MISS", partialResp.headers["X-Cache"])
        assertEquals("no-store", partialResp.headers[HttpHeaders.CacheControl])
        assertPartialOverview(json.decodeFromString(AccountOverviewDto.serializer(), partialResp.bodyAsText()), cache)

        // Recover downstream sections -> next call must MISS cache and succeed completely.
        slowStatement.set(false)
        failJournal.set(false)

        val recoveredResp = client.get("/api/v1/bff/accounts/$accountId/overview")
        assertEquals(HttpStatusCode.OK, recoveredResp.status)
        assertEquals("MISS", recoveredResp.headers["X-Cache"])
        assertEquals("private, max-age=5", recoveredResp.headers[HttpHeaders.CacheControl])
        val recoveredDto = json.decodeFromString(AccountOverviewDto.serializer(), recoveredResp.bodyAsText())
        assertFalse(recoveredDto.partial)
        assertTrue(recoveredDto.degradedSections.isEmpty())
        assertEquals(100L, recoveredDto.journalTotals?.debitTotalCents)
        assertEquals(200L, recoveredDto.journalTotals?.creditTotalCents)
        assertEquals(1, cache.size())

        assertEquals("HIT", client.get("/api/v1/bff/accounts/$accountId/overview").headers["X-Cache"])
        assertEquals(2, outboxCalls.get())
        assertDegradedMetrics(metrics.scrape())
    }

    @Test
    fun bffEndpointValidatesUuidAndLimitAndSkipsFanOutOn404() = testApplication {
        val statementInvocations = AtomicInteger(0)
        val bff = AccountOverviewBff(
            fetchAccount = { id -> accounts.get(id) },
            fetchRecentTransactions = { _, _ ->
                statementInvocations.incrementAndGet()
                emptyList()
            },
            fetchJournalTotals = { AccountJournalTotalsDto(0L, 0L) },
            fetchOutboxSummary = { AccountOutboxSummaryDto(0L, 0L, 0L, 0L, 0L) },
        )

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                accountOverviewBff = bff,
            )
        }

        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/bff/accounts/not-a-uuid/overview").status)
        listOf(
            "/api/v1/bff/accounts/$accountId/overview?limit=0",
            "/api/v1/bff/accounts/$accountId/overview?limit=-1",
            "/api/v1/bff/accounts/$accountId/overview?limit=51",
            "/api/v1/bff/accounts/$accountId/overview?limit=abc",
            "/api/v1/bff/accounts/$accountId/overview?limit=",
            "/api/v1/bff/accounts/$accountId/overview?limit=5&limit=10",
        ).forEach { path ->
            assertEquals(HttpStatusCode.BadRequest, client.get(path).status, "Expected 400 for $path")
        }

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/bff/accounts/${UUID.randomUUID()}/overview").status)
        assertEquals(0, statementInvocations.get(), "Fan-out must not execute when account is missing")
    }

    @Test
    fun bffFansOutNonCriticalSectionsConcurrently() = runTest {
        val txStarted = CompletableDeferred<Unit>()
        val journalStarted = CompletableDeferred<Unit>()
        val outboxStarted = CompletableDeferred<Unit>()

        val bff = AccountOverviewBff(
            fetchAccount = { id -> accounts.get(id) },
            fetchRecentTransactions = { _, _ ->
                txStarted.complete(Unit)
                journalStarted.await()
                outboxStarted.await()
                emptyList()
            },
            fetchJournalTotals = {
                journalStarted.complete(Unit)
                txStarted.await()
                outboxStarted.await()
                AccountJournalTotalsDto(0L, 0L)
            },
            fetchOutboxSummary = {
                outboxStarted.complete(Unit)
                txStarted.await()
                journalStarted.await()
                AccountOutboxSummaryDto(0L, 0L, 0L, 0L, 0L)
            },
            sectionTimeoutMs = 1_000L,
        )

        val result = assertNotNull(bff.getOverview(accountId))
        assertFalse(result.overview.partial)
        assertTrue(txStarted.isCompleted && journalStarted.isCompleted && outboxStarted.isCompleted)
    }

    private fun seedPaymentsAndDeadLetter() {
        val payments = PaymentRepository(outbox = outbox, ledger = ledger)
        val pay1 = payments.pay(
            PaymentRequestDto(accountId.toString(), 1_500L, "Bakery", "bff-pay-1"),
            headerKey = "bff-pay-1",
        )
        val pay2 = payments.pay(
            PaymentRequestDto(accountId.toString(), 2_000L, "Bookshop", "bff-pay-2"),
            headerKey = "bff-pay-2",
        )
        val pay1OutboxId = findOutboxIdForAggregate(UUID.fromString(pay1.transactionId))
        outbox.markSent(pay1OutboxId)
        val dlqEventId = outbox.enqueue(
            OutboxDraft("payment", UUID.fromString(pay2.transactionId), "payment.completed", "{}"),
        )
        outbox.markDeadLetter(dlqEventId, "permanent failure")
    }

    private fun assertAggregatedOverview(overview: AccountOverviewDto) {
        assertFalse(overview.partial)
        assertTrue(overview.degradedSections.isEmpty())
        assertEquals(1, overview.limit)
        assertEquals(accountId.toString(), overview.account.id)
        assertEquals(6_500L, overview.account.balanceCents)
        assertEquals(1, overview.recentTransactions.size)
        assertEquals(3_500L, overview.journalTotals?.debitTotalCents)
        assertEquals(0L, overview.journalTotals?.creditTotalCents)

        val outboxSummary = assertNotNull(overview.outboxSummary)
        assertEquals(3L, outboxSummary.totalEvents)
        assertEquals(1L, outboxSummary.pendingCount)
        assertEquals(1L, outboxSummary.sentCount)
        assertEquals(1L, outboxSummary.deadLetterCount)
        assertEquals(0L, outboxSummary.failedCount)
    }

    private fun buildControlledBff(
        failJournal: AtomicBoolean,
        slowStatement: AtomicBoolean,
        outboxCalls: AtomicInteger,
        cache: InMemoryTtlCache,
        metrics: LedgerMetrics,
    ): AccountOverviewBff = AccountOverviewBff(
        fetchAccount = { id -> accounts.get(id) },
        fetchRecentTransactions = { _, _ ->
            if (slowStatement.get()) delay(250L)
            emptyList()
        },
        fetchJournalTotals = {
            if (failJournal.get()) throw IllegalStateException("ledger read unavailable")
            AccountJournalTotalsDto(debitTotalCents = 100L, creditTotalCents = 200L)
        },
        fetchOutboxSummary = {
            outboxCalls.incrementAndGet()
            AccountOutboxSummaryDto(totalEvents = 1L, pendingCount = 1L, failedCount = 0L, sentCount = 0L, deadLetterCount = 0L)
        },
        cache = cache,
        metrics = metrics,
        outboxBreaker = CircuitBreaker(name = "outbox.test", failureThreshold = 1, openDurationMs = 60_000L),
        sectionTimeoutMs = 50L,
        cacheTtlMs = 5_000L,
    )

    private suspend fun assertPartialOverview(partialDto: AccountOverviewDto, cache: InMemoryTtlCache) {
        assertTrue(partialDto.partial)
        assertEquals(listOf("statement", "journal"), partialDto.degradedSections)
        assertTrue(partialDto.recentTransactions.isEmpty())
        assertNull(partialDto.journalTotals)
        assertNotNull(partialDto.outboxSummary)
        assertEquals(0, cache.size(), "Partial responses must not be cached")
    }

    private fun assertDegradedMetrics(scrape: String) {
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="miss",partial="true"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="miss",partial="false"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="hit",partial="false"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_requests_total{cache="hit",partial="true"}""", "0.0")
        assertMetricValue(scrape, """openpay_bff_degraded_sections_total{section="statement"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_degraded_sections_total{section="journal"}""", "1.0")
        assertMetricValue(scrape, """openpay_bff_degraded_sections_total{section="outbox"}""", "0.0")
    }

    private fun insertAccount(name: String, initialBalance: Long): UUID {
        val id = UUID.randomUUID()
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        transaction {
            AccountsTable.insert {
                it[AccountsTable.id] = id
                it[ownerName] = name
                it[email] = "bff-$id@example.test"
                it[balance] = initialBalance
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = now
                it[updatedAt] = now
            }
        }
        return id
    }

    private fun findOutboxIdForAggregate(aggregateId: UUID): UUID =
        UUID.fromString(
            outbox.listSummaries(status = OutboxEventStatus.PENDING, limit = 50)
                .first { it.aggregateId == aggregateId.toString() }
                .id,
        )

    private fun assertMetricValue(scrapeBody: String, sampleKey: String, expectedValue: String) {
        val line = scrapeBody.lineSequence().firstOrNull { it.startsWith("$sampleKey ") }
        assertTrue(line != null, "Missing metric '$sampleKey' in:\n$scrapeBody")
        assertEquals("$sampleKey $expectedValue", line.trim())
    }
}
