package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.model.PaymentCompletedPayload
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.OutboxDraft
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OutboxPaymentIntegrationTest {
    private val outbox = OutboxRepository()
    private val payments = PaymentRepository(outbox)
    private lateinit var accountId: UUID

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        transaction {
            accountId = UUID.randomUUID()
            AccountsTable.insert {
                it[id] = accountId
                it[ownerName] = "Test Holder"
                it[email] = "holder-${UUID.randomUUID()}@example.test"
                it[balance] = 10_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun paymentCreationWritesTransactionAndOutboxAtomically() {
        val request = PaymentRequestDto(accountId.toString(), 2_500L, "Merchant A", "idem-1")
        val result = payments.pay(request, headerKey = "idem-header-1")

        assertEquals(7_500L, result.newBalanceCents)
        val events = outbox.fetchPending(now = OffsetDateTime.now().plusSeconds(1), limit = 10)
        assertEquals(1, events.size)
        assertEquals("payment", events[0].aggregateType)
        assertEquals(result.transactionId, events[0].aggregateId)
        assertEquals("payment.completed", events[0].eventType)
        assertEquals(OutboxEventStatus.PENDING, events[0].status)

        val payload = Json.decodeFromString(PaymentCompletedPayload.serializer(), events[0].payload)
        assertEquals("idem-header-1", payload.idempotencyKey)
        assertEquals(2_500L, payload.amountCents)
        assertEquals(7_500L, payload.newBalanceCents)
    }

    @Test
    fun duplicateIdempotencyKeyReturnsExistingWithoutExtraOutboxEvent() {
        val request = PaymentRequestDto(accountId.toString(), 1_500L, "Merchant B", "idem-dup")
        val first = payments.pay(request, headerKey = null)
        val second = payments.pay(request, headerKey = "idem-dup")

        assertEquals(first.transactionId, second.transactionId)
        assertEquals(8_500L, second.newBalanceCents)
        assertEquals(1L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(1L, transaction { OutboxEventsTable.selectAll().count() })
    }

    @Test
    fun failedPaymentLeavesNoTransactionOrOutboxEvent() {
        val request = PaymentRequestDto(accountId.toString(), 50_000L, "Too Expensive", "idem-fail")
        assertFailsWith<IllegalArgumentException> {
            payments.pay(request, headerKey = null)
        }
        assertEquals(0L, transaction { TransactionsTable.selectAll().count() })
        assertEquals(0L, transaction { OutboxEventsTable.selectAll().count() })
        assertEquals(0L, transaction { JournalEntriesTable.selectAll().count() })
        assertEquals(0L, transaction { LedgerLinesTable.selectAll().count() })
    }

    @Test
    fun claimPendingLeasesRowsSoImmediateSecondClaimSkipsThem() {
        val base = OffsetDateTime.parse("2026-01-01T12:00:00Z")
        val id = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "e1", "{}"), now = base)

        val first = outbox.claimPending(now = base, limit = 10, leaseSeconds = 30)
        assertEquals(listOf(id.toString()), first.map { it.id })

        val immediate = outbox.claimPending(now = base.plusSeconds(10), limit = 10, leaseSeconds = 30)
        assertTrue(immediate.isEmpty())

        val afterLease = outbox.claimPending(now = base.plusSeconds(30), limit = 10, leaseSeconds = 30)
        assertEquals(listOf(id.toString()), afterLease.map { it.id })
    }

    @Test
    fun fetchPendingRespectsNextAttemptWindow() {
        val base = OffsetDateTime.parse("2026-01-01T12:00:00Z")
        val dueId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "e1", "{}"), now = base)
        val futureId = outbox.enqueue(OutboxDraft("payment", UUID.randomUUID(), "e2", "{}"), now = base)
        outbox.markFailed(futureId, "temporary", nextAttemptAt = base.plusSeconds(30), now = base)

        val dueNow = outbox.fetchPending(now = base.plusSeconds(10), limit = 10)
        assertEquals(listOf(dueId.toString()), dueNow.map { it.id })

        val dueLater = outbox.fetchPending(now = base.plusSeconds(30), limit = 10)
        assertTrue(dueLater.map { it.id }.containsAll(listOf(dueId.toString(), futureId.toString())))
    }
}
