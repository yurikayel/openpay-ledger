package com.openpay.ledger.presentation

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.data.remote.apiBaseUrl
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

object DemoAccountProvider {
    suspend fun resolveAccountId(): String {
        val client = HttpClient {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        return try {
            val accounts: List<Account> = client.get("${apiBaseUrl()}/api/v1/accounts").body()
            accounts.firstOrNull()?.id ?: error("No demo account in database")
        } finally {
            client.close()
        }
    }
}
