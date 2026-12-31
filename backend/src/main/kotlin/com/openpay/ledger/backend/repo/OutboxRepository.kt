package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.OutboxEventDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.OutboxEventSummaryDto
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

sealed interface ReplayOutcome {
    data class Replayed(val event: OutboxEventDto) : ReplayOutcome
    data object NotFound : ReplayOutcome
    data class NotDeadLetter(val currentStatus: OutboxEventStatus) : ReplayOutcome
}

data class OutboxDraft(
    val aggregateType: String,
    val aggregateId: UUID,
    val eventType: String,
    val payload: String,
    val maxAttempts: Int = OutboxRepository.DEFAULT_MAX_ATTEMPTS,
)

class OutboxRepository {
    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_LEASE_SECONDS = 30L
        const val DEFAULT_LIST_LIMIT = 50
        const val MAX_LIST_LIMIT = 200
        const val MAX_LAST_ERROR_LENGTH = 500
        private val NEWLINE_REGEX = Regex("[\\r\\n]+")
        private val RETRYABLE_STATUSES = listOf(
            OutboxEventStatus.PENDING.name,
            OutboxEventStatus.FAILED.name,
        )
        private const val FETCH_PENDING_SKIP_LOCKED_SQL = """
            SELECT id, aggregate_type, aggregate_id, event_type, payload, status,
                   attempts, max_attempts, next_attempt_at, last_error, created_at
            FROM outbox_events
            WHERE status IN ('PENDING', 'FAILED') AND next_attempt_at <= ?
            ORDER BY next_attempt_at ASC, created_at ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
        """
    }

    /** Inserts an outbox row within the caller's active Exposed transaction. */
    fun enqueueInTransaction(draft: OutboxDraft, now: OffsetDateTime = OffsetDateTime.now()): UUID {
        require(draft.maxAttempts > 0) { "maxAttempts must be positive" }
        val eventId = UUID.randomUUID()
        OutboxEventsTable.insert {
            it[id] = eventId
            it[aggregateType] = draft.aggregateType
            it[aggregateId] = draft.aggregateId
            it[eventType] = draft.eventType
            it[payload] = draft.payload
            it[status] = OutboxEventStatus.PENDING.name
            it[attempts] = 0
            it[maxAttempts] = draft.maxAttempts
            it[nextAttemptAt] = now
            it[lastError] = null
            it[createdAt] = now
            it[updatedAt] = now
        }
        return eventId
    }

    fun enqueue(draft: OutboxDraft, now: OffsetDateTime = OffsetDateTime.now()): UUID =
        transaction { enqueueInTransaction(draft, now) }

    /**
     * Fetches due `PENDING` / `FAILED` rows ordered by `nextAttemptAt` and `createdAt`.
     * Uses `FOR UPDATE SKIP LOCKED` on PostgreSQL and falls back to a standard Exposed
     * query on H2 so local tests work without Docker.
     */
    fun fetchPending(now: OffsetDateTime = OffsetDateTime.now(), limit: Int = 50): List<OutboxEventDto> =
        transaction {
            require(limit > 0) { "limit must be positive" }
            selectDueRows(now, limit)
        }

    /**
     * Claims due rows atomically by locking them (`FOR UPDATE SKIP LOCKED` on PostgreSQL)
     * and advancing `nextAttemptAt` by `leaseSeconds` so concurrent workers do not
     * double-dispatch the same event while external HTTP delivery is in flight.
     */
    fun claimPending(
        now: OffsetDateTime = OffsetDateTime.now(),
        limit: Int = 50,
        leaseSeconds: Long = DEFAULT_LEASE_SECONDS,
    ): List<OutboxEventDto> = transaction {
        require(limit > 0) { "limit must be positive" }
        require(leaseSeconds > 0) { "leaseSeconds must be positive" }
        val claimed = selectDueRows(now, limit)
        if (claimed.isEmpty()) return@transaction emptyList()
        val ids = claimed.map { UUID.fromString(it.id) }
        val leaseUntil = now.plusSeconds(leaseSeconds)
        OutboxEventsTable.update({ OutboxEventsTable.id inList ids }) {
            it[nextAttemptAt] = leaseUntil
            it[updatedAt] = now
        }
        claimed
    }

    fun findById(id: UUID): OutboxEventDto? = transaction {
        OutboxEventsTable
            .selectAll()
            .where { OutboxEventsTable.id eq id }
            .firstOrNull()
            ?.let(::rowToDto)
    }

    fun countByStatus(statuses: Collection<OutboxEventStatus>): Long = transaction {
        if (statuses.isEmpty()) return@transaction 0L
        OutboxEventsTable
            .selectAll()
            .where { OutboxEventsTable.status inList statuses.map { it.name } }
            .count()
    }

    /**
     * Counts outbox events correlated with payments/refunds belonging to [accountId],
     * grouped by [OutboxEventStatus]. Uses `aggregate_type = 'payment'` and a subquery
     * over `transactions.id` so no schema migration or payload scan is required.
     */
    fun countByStatusForAccount(accountId: UUID): Map<OutboxEventStatus, Long> = transaction {
        val accountTxIds = TransactionsTable
            .select(TransactionsTable.id)
            .where { TransactionsTable.accountId eq accountId }
        val countExpr = OutboxEventsTable.id.count()
        val counts = OutboxEventStatus.entries.associateWith { 0L }.toMutableMap()
        OutboxEventsTable
            .select(OutboxEventsTable.status, countExpr)
            .where {
                (OutboxEventsTable.aggregateType eq "payment") and
                    (OutboxEventsTable.aggregateId inSubQuery accountTxIds)
            }
            .groupBy(OutboxEventsTable.status)
            .forEach { row ->
                val status = OutboxEventStatus.valueOf(row[OutboxEventsTable.status])
                counts[status] = row[countExpr]
            }
        counts
    }

    /**
     * Lists safe operational summaries (omitting raw payload and truncating `lastError`),
     * ordered deterministically by `created_at DESC, id DESC`.
     */
    fun listSummaries(
        status: OutboxEventStatus? = null,
        limit: Int = DEFAULT_LIST_LIMIT,
        offset: Long = 0L,
    ): List<OutboxEventSummaryDto> = transaction {
        require(limit in 1..MAX_LIST_LIMIT) { "limit must be between 1 and $MAX_LIST_LIMIT" }
        require(offset >= 0L) { "offset must be non-negative" }
        val query = if (status != null) {
            OutboxEventsTable.selectAll().where { OutboxEventsTable.status eq status.name }
        } else {
            OutboxEventsTable.selectAll()
        }
        query
            .orderBy(
                OutboxEventsTable.createdAt to SortOrder.DESC,
                OutboxEventsTable.id to SortOrder.DESC,
            )
            .limit(limit)
            .offset(offset)
            .map(::rowToSummaryDto)
    }

    fun markSent(id: UUID, now: OffsetDateTime = OffsetDateTime.now()): Boolean = transaction {
        val updated = OutboxEventsTable.update({ OutboxEventsTable.id eq id }) {
            it[status] = OutboxEventStatus.SENT.name
            it[lastError] = null
            it[updatedAt] = now
        }
        updated > 0
    }

    fun markFailed(
        id: UUID,
        error: String,
        nextAttemptAt: OffsetDateTime,
        now: OffsetDateTime = OffsetDateTime.now(),
    ): Boolean = transaction {
        val current = currentAttempts(id) ?: return@transaction false
        OutboxEventsTable.update({ OutboxEventsTable.id eq id }) {
            it[status] = OutboxEventStatus.FAILED.name
            it[attempts] = current + 1
            it[lastError] = error
            it[OutboxEventsTable.nextAttemptAt] = nextAttemptAt
            it[updatedAt] = now
        } > 0
    }

    fun markDeadLetter(
        id: UUID,
        error: String,
        now: OffsetDateTime = OffsetDateTime.now(),
    ): Boolean = transaction {
        val current = currentAttempts(id) ?: return@transaction false
        OutboxEventsTable.update({ OutboxEventsTable.id eq id }) {
            it[status] = OutboxEventStatus.DEAD_LETTER.name
            it[attempts] = current + 1
            it[lastError] = error
            it[updatedAt] = now
        } > 0
    }

    /**
     * Atomically transitions a `DEAD_LETTER` outbox event back to `PENDING` (`attempts = 0`,
     * `next_attempt_at = now`, `last_error = null`) and records an `OUTBOX_REPLAY` audit event.
     */
    fun replayDeadLetter(
        id: UUID,
        actor: String = "admin",
        now: OffsetDateTime = OffsetDateTime.now(),
    ): ReplayOutcome = transaction {
        val updated = OutboxEventsTable.update({
            (OutboxEventsTable.id eq id) and (OutboxEventsTable.status eq OutboxEventStatus.DEAD_LETTER.name)
        }) {
            it[status] = OutboxEventStatus.PENDING.name
            it[attempts] = 0
            it[nextAttemptAt] = now
            it[lastError] = null
            it[updatedAt] = now
        }
        if (updated == 0) {
            val existing = OutboxEventsTable.selectAll().where { OutboxEventsTable.id eq id }.firstOrNull()
                ?: return@transaction ReplayOutcome.NotFound
            return@transaction ReplayOutcome.NotDeadLetter(
                OutboxEventStatus.valueOf(existing[OutboxEventsTable.status]),
            )
        }
        recordReplayAudit(id, actor, now)
        val replayed = OutboxEventsTable.selectAll().where { OutboxEventsTable.id eq id }.first()
        ReplayOutcome.Replayed(rowToDto(replayed))
    }

    private fun recordReplayAudit(eventId: UUID, actor: String, now: OffsetDateTime) {
        AuditEventsTable.insert {
            it[AuditEventsTable.id] = UUID.randomUUID()
            it[AuditEventsTable.actor] = actor
            it[AuditEventsTable.action] = "OUTBOX_REPLAY"
            it[AuditEventsTable.entityType] = "outbox_event"
            it[AuditEventsTable.entityId] = eventId
            it[AuditEventsTable.createdAt] = now
        }
    }

    private fun selectDueRows(now: OffsetDateTime, limit: Int): List<OutboxEventDto> {
        val jdbcConn = TransactionManager.current().connection.connection as? Connection
        if (jdbcConn != null && isPostgreSql(jdbcConn)) {
            return selectDueRowsSkipLocked(jdbcConn, now, limit)
        }
        return OutboxEventsTable
            .selectAll()
            .where {
                (OutboxEventsTable.status inList RETRYABLE_STATUSES) and
                    (OutboxEventsTable.nextAttemptAt lessEq now)
            }
            .orderBy(
                OutboxEventsTable.nextAttemptAt to SortOrder.ASC,
                OutboxEventsTable.createdAt to SortOrder.ASC,
            )
            .limit(limit)
            .map(::rowToDto)
    }

    private fun selectDueRowsSkipLocked(
        connection: Connection,
        now: OffsetDateTime,
        limit: Int,
    ): List<OutboxEventDto> = connection.prepareStatement(FETCH_PENDING_SKIP_LOCKED_SQL).use { stmt ->
        stmt.setObject(1, now)
        stmt.setInt(2, limit)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(resultSetToDto(rs))
                }
            }
        }
    }

    private fun isPostgreSql(connection: Connection): Boolean =
        connection.metaData.databaseProductName.contains("PostgreSQL", ignoreCase = true)

    private fun currentAttempts(id: UUID): Int? = OutboxEventsTable
        .selectAll()
        .where { OutboxEventsTable.id eq id }
        .firstOrNull()
        ?.get(OutboxEventsTable.attempts)

    private fun rowToDto(row: ResultRow): OutboxEventDto = OutboxEventDto(
        id = row[OutboxEventsTable.id].toString(),
        aggregateType = row[OutboxEventsTable.aggregateType],
        aggregateId = row[OutboxEventsTable.aggregateId].toString(),
        eventType = row[OutboxEventsTable.eventType],
        payload = row[OutboxEventsTable.payload],
        status = OutboxEventStatus.valueOf(row[OutboxEventsTable.status]),
        attempts = row[OutboxEventsTable.attempts],
        maxAttempts = row[OutboxEventsTable.maxAttempts],
        nextAttemptAtIso = row[OutboxEventsTable.nextAttemptAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastError = row[OutboxEventsTable.lastError],
        createdAtIso = row[OutboxEventsTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )

    private fun rowToSummaryDto(row: ResultRow): OutboxEventSummaryDto = OutboxEventSummaryDto(
        id = row[OutboxEventsTable.id].toString(),
        aggregateType = row[OutboxEventsTable.aggregateType],
        aggregateId = row[OutboxEventsTable.aggregateId].toString(),
        eventType = row[OutboxEventsTable.eventType],
        status = OutboxEventStatus.valueOf(row[OutboxEventsTable.status]),
        attempts = row[OutboxEventsTable.attempts],
        maxAttempts = row[OutboxEventsTable.maxAttempts],
        nextAttemptAtIso = row[OutboxEventsTable.nextAttemptAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastError = sanitizeLastError(row[OutboxEventsTable.lastError]),
        createdAtIso = row[OutboxEventsTable.createdAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        updatedAtIso = row[OutboxEventsTable.updatedAt].format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )

    private fun sanitizeLastError(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val singleLine = raw.replace(NEWLINE_REGEX, " ").trim()
        return if (singleLine.length <= MAX_LAST_ERROR_LENGTH) {
            singleLine
        } else {
            singleLine.substring(0, MAX_LAST_ERROR_LENGTH) + "..."
        }
    }

    private fun resultSetToDto(rs: ResultSet): OutboxEventDto = OutboxEventDto(
        id = rs.getObject("id", UUID::class.java).toString(),
        aggregateType = rs.getString("aggregate_type"),
        aggregateId = rs.getObject("aggregate_id", UUID::class.java).toString(),
        eventType = rs.getString("event_type"),
        payload = rs.getString("payload"),
        status = OutboxEventStatus.valueOf(rs.getString("status")),
        attempts = rs.getInt("attempts"),
        maxAttempts = rs.getInt("max_attempts"),
        nextAttemptAtIso = rs.getObject("next_attempt_at", OffsetDateTime::class.java)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastError = rs.getString("last_error"),
        createdAtIso = rs.getObject("created_at", OffsetDateTime::class.java)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )
}
