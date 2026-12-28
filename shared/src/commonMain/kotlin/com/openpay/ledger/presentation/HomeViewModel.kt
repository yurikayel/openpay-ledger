package com.openpay.ledger.presentation

import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.model.AccountStatus
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.PaymentQueuedException
import com.openpay.ledger.domain.repository.PaymentRepository
import com.openpay.ledger.domain.repository.StatementRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.tatarka.inject.annotations.Inject
import kotlin.random.Random

class HomeViewModel @Inject constructor(
    private val api: OpenPayApi,
    private val accounts: AccountRepository,
    private val statements: StatementRepository,
    private val payments: PaymentRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var accountId: String? = null

    init {
        scope.launch {
            payments.observeQueueState().collect { queueState ->
                _uiState.update {
                    it.copy(
                        pendingPayments = queueState.pendingCount,
                        deadLetterPayments = queueState.deadLetterCount,
                    )
                }
            }
        }
        scope.launch { bootstrap() }
    }

    fun refresh() {
        val id = accountId ?: return
        scope.launch {
            _uiState.update { it.copy(isRefreshing = true, error = null) }
            runCatching {
                payments.flushPending()
                accounts.refreshAccount(id)
                statements.refreshStatement(id)
            }.onFailure { e ->
                _uiState.update { it.copy(error = e.message ?: "Sync failed") }
            }
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    fun payDemo(amountCents: Long = 1000L) {
        val id = accountId ?: return
        val status = _uiState.value.account?.status
        if (status == AccountStatus.BLOCKED) {
            _uiState.update { it.copy(error = "Account is blocked") }
            return
        }
        scope.launch {
            _uiState.update { it.copy(isPaying = true, error = null) }
            runCatching {
                payments.sendPayment(
                    PaymentRequest(
                        accountId = id,
                        amountCents = amountCents,
                        counterparty = "Demo Merchant",
                        idempotencyKey = "demo-${Random.nextLong()}",
                    ),
                )
            }.onFailure { e ->
                val message = if (e is PaymentQueuedException) {
                    "Offline: payment queued for retry"
                } else {
                    e.message ?: "Payment failed"
                }
                _uiState.update { it.copy(error = message) }
            }
            _uiState.update { it.copy(isPaying = false) }
        }
    }

    fun retryDeadLetters() {
        scope.launch {
            _uiState.update { it.copy(isRefreshing = true, error = null) }
            runCatching {
                payments.retryDeadLetters()
                accountId?.let { id ->
                    accounts.refreshAccount(id)
                    statements.refreshStatement(id)
                }
            }.onFailure { e ->
                _uiState.update { it.copy(error = e.message ?: "Dead-letter retry failed") }
            }
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    fun discardDeadLetter(idempotencyKey: String) {
        scope.launch {
            _uiState.update { it.copy(isRefreshing = true, error = null) }
            runCatching {
                payments.discardDeadLetter(idempotencyKey)
            }.onFailure { e ->
                _uiState.update { it.copy(error = e.message ?: "Dead-letter discard failed") }
            }
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    fun clearDeadLetters() {
        scope.launch {
            _uiState.update { it.copy(isRefreshing = true, error = null) }
            runCatching {
                payments.deadLetterKeys().forEach { key ->
                    payments.discardDeadLetter(key)
                }
            }.onFailure { e ->
                _uiState.update { it.copy(error = e.message ?: "Dead-letter clear failed") }
            }
            _uiState.update { it.copy(isRefreshing = false) }
        }
    }

    fun onCleared() {
        scope.cancel()
    }

    private suspend fun bootstrap() {
        _uiState.update { it.copy(isLoading = true) }
        runCatching {
            val id = api.listAccounts().firstOrNull()?.id ?: error("No demo account in database")
            accountId = id
            runCatching { payments.flushPending() }
            accounts.refreshAccount(id)
            statements.refreshStatement(id)
            combine(
                accounts.observeAccount(id),
                statements.observeStatement(id),
            ) { account, txs ->
                account to txs
            }.collect { (account, txs) ->
                _uiState.update {
                    it.copy(
                        account = account,
                        transactions = txs,
                        isLoading = false,
                        error = null,
                    )
                }
            }
        }.onFailure { e ->
            _uiState.update { it.copy(isLoading = false, error = e.message ?: "Bootstrap failed") }
        }
    }
}

data class HomeUiState(
    val account: com.openpay.ledger.domain.model.Account? = null,
    val transactions: List<com.openpay.ledger.domain.model.Transaction> = emptyList(),
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val isPaying: Boolean = false,
    val error: String? = null,
    val pendingPayments: Int = 0,
    val deadLetterPayments: Int = 0,
)
