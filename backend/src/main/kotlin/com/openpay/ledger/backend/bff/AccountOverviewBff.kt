package com.openpay.ledger.backend.bff

import com.openpay.ledger.backend.cache.InMemoryTtlCache
import com.openpay.ledger.backend.cache.ResponseCache
import com.openpay.ledger.backend.model.AccountDto
import com.openpay.ledger.backend.model.AccountJournalTotalsDto
import com.openpay.ledger.backend.model.AccountOutboxSummaryDto
import com.openpay.ledger.backend.model.AccountOverviewDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.TransactionDto
import com.openpay.ledger.backend.observability.BffCacheOutcome
import com.openpay.ledger.backend.observability.BffSection
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.resilience.CircuitBreaker
import com.openpay.ledger.backend.resilience.CircuitBreakerOpenException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.UUID

data class BffOverviewResult(
    val overview: AccountOverviewDto,
    val cacheOutcome: BffCacheOutcome,
)

/**
 * Parallel BFF aggregator for `GET /api/v1/bff/accounts/{id}/overview`.
 *
 * The account lookup is critical (`404` if missing) and runs before fanning out so
 * nonexistent account IDs do not trigger unnecessary downstream queries. Once found,
 * statement, ledger totals, and outbox summary execute concurrently inside
 * `coroutineScope { async { ... } }`, each guarded by a per-section [withTimeout]
 * and [CircuitBreaker] that degrade gracefully (`partial = true`, `degradedSections`).
 *
 * Only complete (`partial = false`) responses are stored in [cache] so transient
 * degradations never poison cached reads.
 */
class AccountOverviewBff(
    private val fetchAccount: suspend (UUID) -> AccountDto?,
    private val fetchRecentTransactions: suspend (UUID, Int) -> List<TransactionDto>,
    private val fetchJournalTotals: suspend (UUID) -> AccountJournalTotalsDto,
    private val fetchOutboxSummary: suspend (UUID) -> AccountOutboxSummaryDto,
    private val cache: ResponseCache = InMemoryTtlCache(),
    private val metrics: LedgerMetrics? = null,
    private val statementBreaker: CircuitBreaker = CircuitBreaker(name = "bff.statement"),
    private val journalBreaker: CircuitBreaker = CircuitBreaker(name = "bff.journal"),
    private val outboxBreaker: CircuitBreaker = CircuitBreaker(name = "bff.outbox"),
    private val sectionTimeoutMs: Long = DEFAULT_SECTION_TIMEOUT_MS,
    val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    private val json: Json = defaultJson,
) {
    private sealed interface SectionOutcome<out T> {
        data class Ok<T>(val value: T) : SectionOutcome<T>
        data object Degraded : SectionOutcome<Nothing>
    }

    companion object {
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 50
        const val DEFAULT_CACHE_TTL_MS = 5_000L
        const val DEFAULT_SECTION_TIMEOUT_MS = 1_500L

        private val logger = LoggerFactory.getLogger(AccountOverviewBff::class.java)
        private val defaultJson = Json { ignoreUnknownKeys = true }

        fun cacheKey(accountId: UUID, limit: Int): String = "bff:overview:$accountId:$limit"

        fun create(
            accounts: AccountRepository = AccountRepository(),
            statements: StatementRepository = StatementRepository(),
            ledger: LedgerRepository = LedgerRepository(),
            outbox: OutboxRepository = OutboxRepository(),
            cache: ResponseCache = InMemoryTtlCache(),
            metrics: LedgerMetrics? = null,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): AccountOverviewBff = AccountOverviewBff(
            fetchAccount = { id -> withContext(ioDispatcher) { accounts.get(id) } },
            fetchRecentTransactions = { id, limit ->
                withContext(ioDispatcher) { statements.list(id, limit = limit, offset = 0L).orEmpty() }
            },
            fetchJournalTotals = { id ->
                withContext(ioDispatcher) { ledger.getAccountLedgerTotals(id) }
            },
            fetchOutboxSummary = { id ->
                withContext(ioDispatcher) {
                    val counts = outbox.countByStatusForAccount(id)
                    toOutboxSummary(counts)
                }
            },
            cache = cache,
            metrics = metrics,
        )

        private fun toOutboxSummary(counts: Map<OutboxEventStatus, Long>): AccountOutboxSummaryDto {
            val pending = counts[OutboxEventStatus.PENDING] ?: 0L
            val failed = counts[OutboxEventStatus.FAILED] ?: 0L
            val sent = counts[OutboxEventStatus.SENT] ?: 0L
            val deadLetter = counts[OutboxEventStatus.DEAD_LETTER] ?: 0L
            return AccountOutboxSummaryDto(
                totalEvents = pending + failed + sent + deadLetter,
                pendingCount = pending,
                failedCount = failed,
                sentCount = sent,
                deadLetterCount = deadLetter,
            )
        }
    }

    init {
        require(sectionTimeoutMs > 0L) { "sectionTimeoutMs must be > 0" }
        require(cacheTtlMs >= 0L) { "cacheTtlMs must be >= 0" }
    }

    suspend fun getOverview(accountId: UUID, limit: Int = DEFAULT_LIMIT): BffOverviewResult? {
        require(limit in 1..MAX_LIMIT) { "limit must be between 1 and $MAX_LIMIT" }
        val key = cacheKey(accountId, limit)
        readCached(key)?.let { cached ->
            metrics?.recordBffRequest(BffCacheOutcome.HIT, cached.partial)
            return BffOverviewResult(cached, BffCacheOutcome.HIT)
        }

        val account = fetchAccount(accountId) ?: return null
        val (txOutcome, journalOutcome, outboxOutcome) = fanOutSections(accountId, limit)
        val degradedSections = collectDegradedSections(txOutcome, journalOutcome, outboxOutcome)
        val partial = degradedSections.isNotEmpty()
        val overview = AccountOverviewDto(
            account = account,
            recentTransactions = (txOutcome as? SectionOutcome.Ok)?.value.orEmpty(),
            journalTotals = (journalOutcome as? SectionOutcome.Ok)?.value,
            outboxSummary = (outboxOutcome as? SectionOutcome.Ok)?.value,
            partial = partial,
            degradedSections = degradedSections,
            limit = limit,
        )
        if (!partial && cacheTtlMs > 0L) {
            cache.put(key, json.encodeToString(AccountOverviewDto.serializer(), overview), cacheTtlMs)
        }
        metrics?.recordBffRequest(BffCacheOutcome.MISS, partial)
        return BffOverviewResult(overview, BffCacheOutcome.MISS)
    }

    private suspend fun fanOutSections(
        accountId: UUID,
        limit: Int,
    ): Triple<
        SectionOutcome<List<TransactionDto>>,
        SectionOutcome<AccountJournalTotalsDto>,
        SectionOutcome<AccountOutboxSummaryDto>,
    > = coroutineScope {
        val txDeferred = async {
            fetchSectionSafely(BffSection.STATEMENT, statementBreaker) {
                fetchRecentTransactions(accountId, limit)
            }
        }
        val journalDeferred = async {
            fetchSectionSafely(BffSection.JOURNAL, journalBreaker) {
                fetchJournalTotals(accountId)
            }
        }
        val outboxDeferred = async {
            fetchSectionSafely(BffSection.OUTBOX, outboxBreaker) {
                fetchOutboxSummary(accountId)
            }
        }
        Triple(txDeferred.await(), journalDeferred.await(), outboxDeferred.await())
    }

    private suspend fun <T> fetchSectionSafely(
        section: BffSection,
        breaker: CircuitBreaker,
        block: suspend () -> T,
    ): SectionOutcome<T> = try {
        val value = breaker.execute {
            withTimeout(sectionTimeoutMs) { block() }
        }
        SectionOutcome.Ok(value)
    } catch (_: TimeoutCancellationException) {
        logger.warn("BFF section '{}' timed out after {}ms", section.tagValue, sectionTimeoutMs)
        metrics?.recordBffDegradedSection(section)
        SectionOutcome.Degraded
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: CircuitBreakerOpenException) {
        logger.warn("BFF section '{}' skipped because circuit breaker is open: {}", section.tagValue, ex.message)
        metrics?.recordBffDegradedSection(section)
        SectionOutcome.Degraded
    } catch (ex: Exception) {
        logger.warn("BFF section '{}' degraded due to {}: {}", section.tagValue, ex::class.simpleName, ex.message)
        metrics?.recordBffDegradedSection(section)
        SectionOutcome.Degraded
    }

    private suspend fun readCached(key: String): AccountOverviewDto? {
        val raw = cache.get(key) ?: return null
        return try {
            json.decodeFromString(AccountOverviewDto.serializer(), raw)
        } catch (ex: SerializationException) {
            logger.warn("Evicting unreadable BFF cache entry due to {}", ex::class.simpleName)
            cache.invalidate(key)
            null
        }
    }

    private fun collectDegradedSections(
        txOutcome: SectionOutcome<*>,
        journalOutcome: SectionOutcome<*>,
        outboxOutcome: SectionOutcome<*>,
    ): List<String> = buildList {
        if (txOutcome is SectionOutcome.Degraded) add(BffSection.STATEMENT.tagValue)
        if (journalOutcome is SectionOutcome.Degraded) add(BffSection.JOURNAL.tagValue)
        if (outboxOutcome is SectionOutcome.Degraded) add(BffSection.OUTBOX.tagValue)
    }
}
