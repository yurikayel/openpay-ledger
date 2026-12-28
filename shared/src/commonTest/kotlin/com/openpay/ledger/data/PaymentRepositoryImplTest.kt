package com.openpay.ledger.data

import com.openpay.ledger.data.local.LocalStore
import com.openpay.ledger.data.offline.OfflinePaymentQueue
import com.openpay.ledger.data.offline.OfflineRetryPolicy
import com.openpay.ledger.data.offline.QueuedPaymentStatus
import com.openpay.ledger.data.remote.HttpStatusException
import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.OfflineQueueState
import com.openpay.ledger.domain.repository.PaymentQueuedException
import com.openpay.ledger.domain.repository.StatementRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaymentRepositoryImplTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeLocalStore : LocalStore {
        var snapshot: String? = null
        override fun observeAccount(accountId: String): Flow<Account?> = MutableStateFlow(null)
        override suspend fun saveAccount(account: Account) {}
        override fun observeTransactions(accountId: String): Flow<List<Transaction>> = MutableStateFlow(emptyList())
        override suspend fun saveTransactions(accountId: String, transactions: List<Transaction>) {}
        override suspend fun loadOfflineQueueSnapshot(): String? = snapshot
        override suspend fun saveOfflineQueueSnapshot(snapshotJson: String) {
            snapshot = snapshotJson
        }
    }

    private class RecordingAccountRepository : AccountRepository {
        val refreshed = mutableListOf<String>()
        override suspend fun refreshAccount(accountId: String): Account {
            refreshed.add(accountId)
            return Account(id = accountId, ownerName = "Test", email = "t@example.com", balanceCents = 9_000L)
        }
        override fun observeAccount(accountId: String): Flow<Account?> = MutableStateFlow(null)
    }

    private class RecordingStatementRepository : StatementRepository {
        val refreshed = mutableListOf<String>()
        override fun observeStatement(accountId: String): Flow<List<Transaction>> = MutableStateFlow(emptyList())
        override suspend fun refreshStatement(accountId: String) {
            refreshed.add(accountId)
        }
    }

    private fun sampleRequest(key: String, amountCents: Long = 1_000L): PaymentRequest = PaymentRequest(
        accountId = "acc-1",
        amountCents = amountCents,
        counterparty = "Merchant",
        idempotencyKey = key,
    )

    private fun buildApi(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): OpenPayApi {
        val client = HttpClient(MockEngine { request -> handler(request) }) {
            install(ContentNegotiation) { json(json) }
        }
        return OpenPayApi(client)
    }

    private fun MockRequestHandleScope.respondJson(
        status: HttpStatusCode,
        body: String,
    ): HttpResponseData = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun acceptedBody(txId: String = "tx-1", newBalanceCents: Long = 9_000L): String =
        json.encodeToString(PaymentResult.serializer(), PaymentResult(txId, newBalanceCents))

    @Test
    fun transient503EnqueuesThenFlushPreservesExactIdempotencyKey() = runTest {
        val seenHeaders = mutableListOf<String?>()
        val seenBodyKeys = mutableListOf<String>()
        var failNext = true
        val api = buildApi { req ->
            seenHeaders.add(req.headers["Idempotency-Key"])
            val body = (req.body as TextContent).text
            seenBodyKeys.add(json.decodeFromString(PaymentRequest.serializer(), body).idempotencyKey)
            if (failNext) {
                respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"down"}""")
            } else {
                respondJson(HttpStatusCode.OK, acceptedBody())
            }
        }
        val local = FakeLocalStore()
        val queue = OfflinePaymentQueue()
        val repo = PaymentRepositoryImpl(api, RecordingAccountRepository(), RecordingStatementRepository(), local, queue)
        val request = sampleRequest("idem-exact-123")

        assertFailsWith<PaymentQueuedException> { repo.sendPayment(request) }
        assertEquals(OfflineQueueState(pendingCount = 1, deadLetterCount = 0), repo.observeQueueState().first())
        assertNotNull(local.snapshot)

        failNext = false
        val summary = repo.flushPending()

        assertEquals(1, summary.sentCount)
        assertEquals(0, summary.retriedCount)
        assertEquals(listOf<String?>("idem-exact-123", "idem-exact-123"), seenHeaders)
        assertEquals(listOf("idem-exact-123", "idem-exact-123"), seenBodyKeys)
        assertEquals(OfflineQueueState(pendingCount = 0, deadLetterCount = 0), repo.observeQueueState().first())
    }

    @Test
    fun transientNetworkExceptionEnqueuesPreservingIdempotencyKey() = runTest {
        var calls = 0
        val api = buildApi {
            calls++
            if (calls == 1) error("Connection reset by peer")
            respondJson(HttpStatusCode.OK, acceptedBody())
        }
        val local = FakeLocalStore()
        val queue = OfflinePaymentQueue()
        val repo = PaymentRepositoryImpl(api, RecordingAccountRepository(), RecordingStatementRepository(), local, queue)

        val ex = assertFailsWith<PaymentQueuedException> { repo.sendPayment(sampleRequest("idem-net-1")) }
        assertEquals("idem-net-1", ex.idempotencyKey)
        assertEquals(1, queue.pendingCount())
        assertEquals(1, repo.retryDue().sentCount)
        assertEquals(0, queue.pendingCount())
    }

    @Test
    fun deterministic4xxClientErrorIsNotEnqueued() = runTest {
        val api = buildApi {
            respondJson(HttpStatusCode.BadRequest, """{"error":"Insufficient funds"}""")
        }
        val local = FakeLocalStore()
        val queue = OfflinePaymentQueue()
        val repo = PaymentRepositoryImpl(api, RecordingAccountRepository(), RecordingStatementRepository(), local, queue)

        val ex = assertFailsWith<HttpStatusException> { repo.sendPayment(sampleRequest("idem-400")) }
        assertEquals(400, ex.statusCode)
        assertEquals(0, queue.pendingCount())
        assertTrue(queue.deadLetterItems().isEmpty())
        assertNull(local.snapshot)
        assertEquals(OfflineQueueState(pendingCount = 0, deadLetterCount = 0), repo.observeQueueState().first())
    }

    @Test
    fun retryBackoffRespectsScheduleAndTransitionsToDeadLetter() = runTest {
        var calls = 0
        val api = buildApi {
            calls++
            respondJson(HttpStatusCode.BadGateway, """{"error":"upstream"}""")
        }
        val local = FakeLocalStore()
        val policy = OfflineRetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 8_000L, maxAttempts = 3)
        val queue = OfflinePaymentQueue(retryPolicy = policy)
        val repo = PaymentRepositoryImpl(api, RecordingAccountRepository(), RecordingStatementRepository(), local, queue)

        assertFailsWith<PaymentQueuedException> { repo.sendPayment(sampleRequest("idem-dlq")) }
        val t0 = queue.allItems().single().enqueuedAtEpochMs

        assertEquals(1, repo.flushPending(nowEpochMs = t0).retriedCount)
        assertEquals(2, calls)

        assertEquals(0, repo.flushPending(nowEpochMs = t0 + 500L).retriedCount)
        assertEquals(2, calls)

        assertEquals(1, repo.flushPending(nowEpochMs = t0 + 1_000L).retriedCount)
        assertEquals(3, calls)

        val finalSummary = repo.flushPending(nowEpochMs = t0 + 3_000L)
        assertEquals(1, finalSummary.deadLetterCount)
        assertEquals(4, calls)
        assertEquals(QueuedPaymentStatus.DEAD_LETTER, queue.allItems().single().status)
        assertEquals(OfflineQueueState(pendingCount = 0, deadLetterCount = 1), repo.observeQueueState().first())

        repo.flushPending(nowEpochMs = t0 + 999_999L)
        assertEquals(4, calls)
    }

    @Test
    fun snapshotPersistenceReloadsQueueAcrossRepositoryInstances() = runTest {
        val local = FakeLocalStore()
        val offlineApi = buildApi {
            respondJson(HttpStatusCode.ServiceUnavailable, """{"error":"offline"}""")
        }
        val repo1 = PaymentRepositoryImpl(
            offlineApi,
            RecordingAccountRepository(),
            RecordingStatementRepository(),
            local,
            OfflinePaymentQueue(),
        )
        assertFailsWith<PaymentQueuedException> { repo1.sendPayment(sampleRequest("idem-reload-7")) }

        var replayedKey: String? = null
        val onlineApi = buildApi { req ->
            replayedKey = req.headers["Idempotency-Key"]
            respondJson(HttpStatusCode.OK, acceptedBody())
        }
        val freshQueue = OfflinePaymentQueue()
        val repo2 = PaymentRepositoryImpl(
            onlineApi,
            RecordingAccountRepository(),
            RecordingStatementRepository(),
            local,
            freshQueue,
        )

        val summary = repo2.flushPending()
        assertEquals(1, summary.sentCount)
        assertEquals("idem-reload-7", replayedKey)
        assertEquals(0, freshQueue.pendingCount())
    }

    @Test
    fun alreadyAcceptedReplaySkipsWithZeroDoubleSubmit() = runTest {
        var calls = 0
        val api = buildApi {
            calls++
            respondJson(HttpStatusCode.OK, acceptedBody())
        }
        val local = FakeLocalStore()
        val queue = OfflinePaymentQueue()
        val repo = PaymentRepositoryImpl(api, RecordingAccountRepository(), RecordingStatementRepository(), local, queue)
        val request = sampleRequest("idem-once")

        repo.sendPayment(request)
        assertEquals(1, calls)

        // Simulate a stale queued entry carrying the same already-accepted idempotency key.
        queue.enqueue(request, nowEpochMs = 0L)
        val summary = repo.flushPending(nowEpochMs = 10_000L)

        assertEquals(1, summary.skippedAcceptedCount)
        assertEquals(0, summary.sentCount)
        assertEquals(1, calls)
        assertEquals(0, queue.pendingCount())
    }
}
