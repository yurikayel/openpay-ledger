package com.openpay.ledger.backend.repo

import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.model.OutboxEventDto
import com.openpay.ledger.backend.model.OutboxEventStatus
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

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
        private val RETRYABLE_STATUSES = listOf(
            OutboxEventStatus.PENDING.name,
            OutboxEventStatus.FAILED.name,
        )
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
     *
     * Note: This query performs an unlocked read suitable for single-worker polling.
     * For multi-replica workers, claim rows inside a transaction using PostgreSQL
     * `FOR UPDATE SKIP LOCKED` (with a fallback for H2) or transition them atomically
     * to an in-flight lease status before dispatching externally.
     */
    fun fetchPending(now: OffsetDateTime = OffsetDateTime.now(), limit: Int = 50): List<OutboxEventDto> =
        transaction {
            require(limit > 0) { "limit must be positive" }
            OutboxEventsTable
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

    fun findById(id: UUID): OutboxEventDto? = transaction {
        OutboxEventsTable
            .selectAll()
            .where { OutboxEventsTable.id eq id }
            .firstOrNull()
            ?.let(::rowToDto)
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
}
