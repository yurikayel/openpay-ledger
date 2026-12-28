package com.openpay.ledger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openpay.ledger.domain.model.AccountStatus
import com.openpay.ledger.presentation.HomeUiState
import com.openpay.ledger.presentation.HomeViewModel

@Composable
fun OpenPayApp(viewModel: HomeViewModel) {
    val state by viewModel.uiState.collectAsState()
    HomeScreen(
        state = state,
        onRefresh = viewModel::refresh,
        onPay = { viewModel.payDemo() },
        onRetryDeadLetters = viewModel::retryDeadLetters,
        onClearDeadLetters = viewModel::clearDeadLetters,
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    onRefresh: () -> Unit,
    onPay: () -> Unit,
    onRetryDeadLetters: () -> Unit = {},
    onClearDeadLetters: () -> Unit = {},
) {
    val isBlocked = state.account?.status == AccountStatus.BLOCKED
    val busy = state.isRefreshing || state.isPaying

    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("OpenPay Ledger", style = MaterialTheme.typography.headlineMedium)
        Text("KMP · Room · Ktor · PostgreSQL", style = MaterialTheme.typography.bodySmall)

        when {
            state.isLoading && state.account == null -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(modifier = Modifier.padding(4.dp))
                    Text("Loading account…")
                }
            }
            state.error != null -> Text("Error: ${state.error}", color = MaterialTheme.colorScheme.error)
        }

        state.account?.let { account ->
            Text(account.ownerName, style = MaterialTheme.typography.titleLarge)
            Text(formatMoney(account.balanceCents), style = MaterialTheme.typography.displaySmall)
            Text(
                "Status: ${account.status.name}",
                color = if (isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRefresh, enabled = !busy) {
                    Text(if (state.isRefreshing) "Syncing…" else "Sync")
                }
                Button(onClick = onPay, enabled = !busy && !isBlocked) {
                    Text(if (state.isPaying) "Paying…" else "Pay R$ 10,00")
                }
            }
            if (isBlocked) {
                Text("Payments disabled while account is blocked.", style = MaterialTheme.typography.bodySmall)
            }
        }

        OfflineQueueSection(
            state = state,
            busy = busy,
            onRetryDeadLetters = onRetryDeadLetters,
            onClearDeadLetters = onClearDeadLetters,
        )

        Text("Statement", style = MaterialTheme.typography.titleMedium)
        if (state.transactions.isEmpty() && !state.isLoading) {
            Text("No transactions yet.", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.transactions) { tx ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(tx.type.name)
                    Text(formatMoney(tx.amountCents))
                }
            }
        }
    }
}

@Composable
private fun OfflineQueueSection(
    state: HomeUiState,
    busy: Boolean,
    onRetryDeadLetters: () -> Unit,
    onClearDeadLetters: () -> Unit,
) {
    if (state.pendingPayments <= 0 && state.deadLetterPayments <= 0) return
    Text(
        "Offline queue: ${state.pendingPayments} pending · ${state.deadLetterPayments} dead-letter",
        style = MaterialTheme.typography.bodySmall,
    )
    if (state.deadLetterPayments > 0) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRetryDeadLetters, enabled = !busy) {
                Text("Retry DLQ")
            }
            OutlinedButton(onClick = onClearDeadLetters, enabled = !busy) {
                Text("Clear DLQ")
            }
        }
    }
}

private fun formatMoney(cents: Long): String {
    val reais = cents / 100
    val centavos = (cents % 100).toString().padStart(2, '0')
    return "R$ $reais,$centavos"
}
