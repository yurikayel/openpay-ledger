package com.openpay.ledger.presentation

import com.openpay.ledger.data.PaymentRepositoryImpl
import com.openpay.ledger.data.local.LocalStore
import com.openpay.ledger.data.offline.OfflinePaymentQueue
import com.openpay.ledger.data.offline.OfflineQueueSnapshot
import com.openpay.ledger.data.offline.OfflineRetryPolicy
import com.openpay.ledger.data.offline.QueuedPaymentStatus
import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.AccountStatus
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.OfflineFlushSummary
import com.openpay.ledger.domain.repository.OfflineQueueState
import com.openpay.ledger.domain.repository.PaymentQueuedException
import com.openpay.ledger.domain.repository.PaymentRepository
import com.openpay.ledger.domain.repository.StatementRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headers
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeViewModelTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val sampleAccount = Account(
        id = "acc-1",
        ownerName = "Demo User",
        email = "demo@example.com",
        balanceCents = 10_000L,
        status = AccountStatus.ACTIVE,
    )

    private class FakeAccountRepository(private val account: Account) : AccountRepository {
        val flow = MutableStateFlow<Account?>(account)
        val refreshed = mutableListOf<String>()

        override suspend fun refreshAccount(accountId: String): Account {
            refreshed.add(accountId)
            return account
        }

        override fun observeAccount(accountId: String): Flow<Account?> = flow
    }

    private class FakeStatementRepository : StatementRepository {
        val flow = MutableStateFlow<List<Transaction>>(emptyList())
        val refreshed = mutableListOf<String>()

        override fun observeStatement(accountId: String): Flow<List<Transaction>> = flow

        override suspend fun refreshStatement(accountId: String) {
            refreshed.add(accountId)
        }
    }

    private class FakePaymentRepository(
        initialDeadLetters: List<String> = emptyList(),
    ) : PaymentRepository {
        val deadLetters = initialDeadLetters.toMutableList()
        val discardedKeys = mutableListOf<String>()
        val queueState = MutableStateFlow(OfflineQueueState(deadLetterCount = deadLetters.size))

        var retryCalls = 0
        var queueOnSend = false
        var retryFailure: Throwable? = null
        var discardFailure: Throwable? = null

        override suspend fun sendPayment(request: PaymentRequest): PaymentResult {
            if (queueOnSend) {
                queueState.value = queueState.value.copy(pendingCount = queueState.value.pendingCount + 1)
                throw PaymentQueuedException(request.idempotencyKey, RuntimeException("503 unavailable"))
            }
            return PaymentResult(transactionId = "tx-1", newBalanceCents = 9_000L)
        }

        override fun observeQueueState(): Flow<OfflineQueueState> = queueState

        override suspend fun retryDeadLetters(): OfflineFlushSummary {
            retryCalls++
            retryFailure?.let { throw it }
            val count = deadLetters.size
            deadLetters.clear()
            queueState.value = queueState.value.copy(deadLetterCount = 0)
            return OfflineFlushSummary(sentCount = count)
        }

        override suspend fun discardDeadLetter(idempotencyKey: String): Boolean {
            discardFailure?.let { throw it }
            discardedKeys.add(idempotencyKey)
            val removed = deadLetters.remove(idempotencyKey)
            queueState.value = queueState.value.copy(deadLetterCount = deadLetters.size)
            return removed
        }

        override suspend fun deadLetterKeys(): List<String> = deadLetters.toList()
    }

    private fun buildApi(): OpenPayApi {
        val body = json.encodeToString(ListSerializer(Account.serializer()), listOf(sampleAccount))
        val client = HttpClient(
            MockEngine {
                respond(
                    content = body,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        ) {
            install(ContentNegotiation) { json(json) }
        }
        return OpenPayApi(client)
    }

    private suspend fun awaitState(
        vm: HomeViewModel,
        predicate: (HomeUiState) -> Boolean,
    ): HomeUiState = withContext(Dispatchers.Default) {
        withTimeout(5_000L) {
            vm.uiState.first(predicate)
        }
    }

    private suspend fun withBootstrappedVm(
        initialDeadLetters: List<String> = emptyList(),
        block: suspend (HomeViewModel, FakeAccountRepository, FakeStatementRepository, FakePaymentRepository) -> Unit,
    ) {
        val accounts = FakeAccountRepository(sampleAccount)
        val statements = FakeStatementRepository()
        val payments = FakePaymentRepository(initialDeadLetters)
        val vm = HomeViewModel(buildApi(), accounts, statements, payments)
        try {
            awaitState(vm) { !it.isLoading && it.account != null && it.deadLetterPayments == initialDeadLetters.size }
            accounts.refreshed.clear()
            statements.refreshed.clear()
            block(vm, accounts, statements, payments)
        } finally {
            vm.onCleared()
        }
    }

    @Test
    fun paymentQueuedExceptionTransitionsUiStateAndIncrementsPendingCount() = runTest {
        withBootstrappedVm { vm, _, _, payments ->
            payments.queueOnSend = true

            vm.payDemo(1_000L)

            val state = awaitState(vm) {
                it.error == "Offline: payment queued for retry" && !it.isPaying && it.pendingPayments == 1
            }
            assertEquals("Offline: payment queued for retry", state.error)
            assertFalse(state.isPaying)
            assertEquals(1, state.pendingPayments)
            assertEquals(0, state.deadLetterPayments)
        }
    }

    @Test
    fun queueStateFlowUpdatesPendingAndDeadLetterCounts() = runTest {
        withBootstrappedVm { vm, _, _, payments ->
            payments.queueState.value = OfflineQueueState(pendingCount = 2, deadLetterCount = 1)
            val first = awaitState(vm) { it.pendingPayments == 2 && it.deadLetterPayments == 1 }
            assertEquals(2, first.pendingPayments)
            assertEquals(1, first.deadLetterPayments)

            payments.queueState.value = OfflineQueueState(pendingCount = 0, deadLetterCount = 3)
            val second = awaitState(vm) { it.pendingPayments == 0 && it.deadLetterPayments == 3 }
            assertEquals(0, second.pendingPayments)
            assertEquals(3, second.deadLetterPayments)
        }
    }

    @Test
    fun retryDeadLettersRefreshesAccountAndStatementAndClearsCount() = runTest {
        withBootstrappedVm(initialDeadLetters = listOf("k-1", "k-2")) { vm, accounts, statements, payments ->
            vm.retryDeadLetters()

            val state = awaitState(vm) {
                payments.retryCalls == 1 && it.deadLetterPayments == 0 && !it.isRefreshing
            }
            assertEquals(1, payments.retryCalls)
            assertEquals(listOf("acc-1"), accounts.refreshed)
            assertEquals(listOf("acc-1"), statements.refreshed)
            assertEquals(0, state.deadLetterPayments)
            assertNull(state.error)
            assertTrue(payments.deadLetters.isEmpty())
        }
    }

    @Test
    fun discardDeadLetterDelegatesKeyAndUpdatesCount() = runTest {
        withBootstrappedVm(initialDeadLetters = listOf("k-1", "k-2")) { vm, _, _, payments ->
            vm.discardDeadLetter("k-1")

            val state = awaitState(vm) { it.deadLetterPayments == 1 && !it.isRefreshing }
            assertEquals(listOf("k-1"), payments.discardedKeys)
            assertEquals(listOf("k-2"), payments.deadLetters)
            assertEquals(1, state.deadLetterPayments)
            assertNull(state.error)
        }
    }

    @Test
    fun clearDeadLettersDiscardsEveryDeadLetterKeyAndResetsCount() = runTest {
        withBootstrappedVm(initialDeadLetters = listOf("k-1", "k-2", "k-3")) { vm, _, _, payments ->
            vm.clearDeadLetters()

            val state = awaitState(vm) { it.deadLetterPayments == 0 && !it.isRefreshing }
            assertEquals(listOf("k-1", "k-2", "k-3"), payments.discardedKeys)
            assertTrue(payments.deadLetters.isEmpty())
            assertEquals(0, state.deadLetterPayments)
            assertNull(state.error)
        }
    }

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

    private fun buildRateLimitedApi(
        seenHeaders: MutableList<String?>,
        seenBodyKeys: MutableList<String>,
        retryAfter: String,
        recoveryStatus: HttpStatusCode,
        isRateLimited: () -> Boolean,
    ): OpenPayApi {
        val accountsBody = json.encodeToString(ListSerializer(Account.serializer()), listOf(sampleAccount))
        val successBody = json.encodeToString(PaymentResult.serializer(), PaymentResult("tx-1", 9_000L))
        val client = HttpClient(
            MockEngine { req ->
                if (req.method == HttpMethod.Get) {
                    return@MockEngine respond(
                        content = accountsBody,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
                seenHeaders.add(req.headers["Idempotency-Key"])
                val reqBody = json.decodeFromString(PaymentRequest.serializer(), (req.body as TextContent).text)
                seenBodyKeys.add(reqBody.idempotencyKey)
                if (isRateLimited()) {
                    respond(
                        content = """{"error":"Rate limit exceeded"}""",
                        status = HttpStatusCode.TooManyRequests,
                        headers = headers {
                            append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                            append(HttpHeaders.RetryAfter, retryAfter)
                        },
                    )
                } else {
                    respond(
                        content = successBody,
                        status = recoveryStatus,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            },
        ) {
            install(ContentNegotiation) { json(json) }
        }
        return OpenPayApi(client)
    }

    private suspend fun withRealQueueVm(
        api: OpenPayApi,
        retryPolicy: OfflineRetryPolicy = OfflineRetryPolicy(),
        block: suspend (HomeViewModel, PaymentRepositoryImpl, OfflinePaymentQueue, FakeLocalStore, FakeAccountRepository, FakeStatementRepository) -> Unit,
    ) {
        val accounts = FakeAccountRepository(sampleAccount)
        val statements = FakeStatementRepository()
        val local = FakeLocalStore()
        val queue = OfflinePaymentQueue(retryPolicy = retryPolicy)
        val repo = PaymentRepositoryImpl(api, accounts, statements, local, queue)
        val vm = HomeViewModel(api, accounts, statements, repo)
        try {
            awaitState(vm) { !it.isLoading && it.account != null }
            accounts.refreshed.clear()
            statements.refreshed.clear()
            block(vm, repo, queue, local, accounts, statements)
        } finally {
            vm.onCleared()
        }
    }

    @Test
    fun retryAndDiscardFailuresSurfaceErrorAndClearRefreshing() = runTest {
        withBootstrappedVm(initialDeadLetters = listOf("k-1")) { vm, _, _, payments ->
            payments.retryFailure = IllegalStateException("Queue storage error")
            vm.retryDeadLetters()

            val retryErr = awaitState(vm) { it.error == "Queue storage error" && !it.isRefreshing }
            assertEquals("Queue storage error", retryErr.error)
            assertFalse(retryErr.isRefreshing)

            payments.discardFailure = IllegalStateException("Discard failed")
            vm.discardDeadLetter("k-1")

            val discardErr = awaitState(vm) { it.error == "Discard failed" && !it.isRefreshing }
            assertEquals("Discard failed", discardErr.error)
            assertFalse(discardErr.isRefreshing)
        }
    }

    @Test
    fun payDemoOn429EnqueuesAndManualRefreshReplaysPreservingIdempotencyKey() = runTest {
        val seenHeaders = mutableListOf<String?>()
        val seenBodyKeys = mutableListOf<String>()
        var rateLimited = true
        val api = buildRateLimitedApi(seenHeaders, seenBodyKeys, "3", HttpStatusCode.Created) { rateLimited }
        withRealQueueVm(api) { vm, _, _, local, accounts, statements ->
            vm.payDemo(1_000L)
            val queued = awaitState(vm) {
                it.error == "Offline: payment queued for retry" && !it.isPaying && it.pendingPayments == 1
            }
            assertEquals(1, queued.pendingPayments)
            assertEquals(0, queued.deadLetterPayments)
            val snapshot = json.decodeFromString(OfflineQueueSnapshot.serializer(), assertNotNull(local.snapshot))
            val queuedItem = snapshot.items.single()
            assertEquals(QueuedPaymentStatus.PENDING, queuedItem.status)
            val originalKey = queuedItem.request.idempotencyKey
            assertEquals(listOf<String?>(originalKey), seenHeaders)
            assertEquals(listOf(originalKey), seenBodyKeys)

            rateLimited = false
            vm.refresh()
            val cleared = awaitState(vm) { it.pendingPayments == 0 && !it.isRefreshing && it.error == null }
            assertEquals(0, cleared.pendingPayments)
            assertEquals(0, cleared.deadLetterPayments)
            assertNull(cleared.error)
            assertEquals(listOf<String?>(originalKey, originalKey), seenHeaders)
            assertEquals(listOf(originalKey, originalKey), seenBodyKeys)
            assertTrue(accounts.refreshed.contains("acc-1"))
            assertTrue(statements.refreshed.contains("acc-1"))
        }
    }

    @Test
    fun payDemoOnRepeated429RecoversViaRetryDeadLettersWithSameIdempotencyKey() = runTest {
        val seenHeaders = mutableListOf<String?>()
        val seenBodyKeys = mutableListOf<String>()
        var rateLimited = true
        val api = buildRateLimitedApi(seenHeaders, seenBodyKeys, "2", HttpStatusCode.OK) { rateLimited }
        val policy = OfflineRetryPolicy(baseDelayMs = 1_000L, maxDelayMs = 4_000L, maxAttempts = 1)
        withRealQueueVm(api, policy) { vm, repo, queue, local, accounts, statements ->
            vm.payDemo(1_000L)
            awaitState(vm) {
                it.error == "Offline: payment queued for retry" && !it.isPaying && it.pendingPayments == 1
            }
            val originalKey = queue.allItems().single().request.idempotencyKey
            val t0 = queue.allItems().single().enqueuedAtEpochMs
            assertEquals(1, repo.flushPending(nowEpochMs = t0).deadLetterCount)
            val dlqState = awaitState(vm) { it.pendingPayments == 0 && it.deadLetterPayments == 1 }
            assertEquals(1, dlqState.deadLetterPayments)
            val lastErr = queue.allItems().single().lastError.orEmpty()
            assertTrue(lastErr.contains("429") && lastErr.contains("retry after 2s"))
            assertNotNull(local.snapshot)

            rateLimited = false
            vm.retryDeadLetters()
            val recovered = awaitState(vm) {
                it.pendingPayments == 0 && it.deadLetterPayments == 0 && !it.isRefreshing && it.error == null
            }
            assertEquals(0, recovered.deadLetterPayments)
            assertEquals(listOf<String?>(originalKey, originalKey, originalKey), seenHeaders)
            assertEquals(listOf(originalKey, originalKey, originalKey), seenBodyKeys)
            assertTrue(accounts.refreshed.contains("acc-1"))
            assertTrue(statements.refreshed.contains("acc-1"))
        }
    }
}
