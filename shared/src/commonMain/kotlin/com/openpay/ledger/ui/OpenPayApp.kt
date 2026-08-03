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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openpay.ledger.presentation.HomeUiState
import com.openpay.ledger.presentation.HomeViewModel

@Composable
fun OpenPayApp(viewModel: HomeViewModel) {
    val state by viewModel.uiState.collectAsState()
    HomeScreen(
        state = state,
        onRefresh = viewModel::refresh,
        onPay = { viewModel.payDemo() },
    )
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    onRefresh: () -> Unit,
    onPay: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("OpenPay Ledger", style = MaterialTheme.typography.headlineMedium)
        Text("Senior portfolio — KMP · Room · Ktor · PostgreSQL", style = MaterialTheme.typography.bodySmall)

        when {
            state.isLoading && state.account == null -> CircularProgressIndicator()
            state.error != null -> Text("Error: ${state.error}", color = MaterialTheme.colorScheme.error)
        }

        state.account?.let { account ->
            Text(account.ownerName, style = MaterialTheme.typography.titleLarge)
            Text(formatMoney(account.balanceCents), style = MaterialTheme.typography.displaySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRefresh) { Text("Sync") }
                Button(onClick = onPay) { Text("Pay R$ 10,00") }
            }
        }

        Text("Statement", style = MaterialTheme.typography.titleMedium)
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

private fun formatMoney(cents: Long): String {
    val reais = cents / 100
    val centavos = (cents % 100).toString().padStart(2, '0')
    return "R$ $reais,$centavos"
}
