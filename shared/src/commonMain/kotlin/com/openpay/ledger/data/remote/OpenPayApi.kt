package com.openpay.ledger.data.remote

import com.openpay.ledger.domain.model.Account
import com.openpay.ledger.domain.model.PaymentRequest
import com.openpay.ledger.domain.model.PaymentResult
import com.openpay.ledger.domain.model.Transaction
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import me.tatarka.inject.annotations.Inject

class HttpStatusException(
    val statusCode: Int,
    override val message: String,
) : Exception(message)

class OpenPayApi @Inject constructor(
    private val client: HttpClient,
) {
    suspend fun getAccount(id: String): Account =
        client.get("$baseUrl/api/v1/accounts/$id").body()

    suspend fun listAccounts(): List<Account> =
        client.get("$baseUrl/api/v1/accounts").body()

    suspend fun getStatement(id: String): List<Transaction> =
        client.get("$baseUrl/api/v1/accounts/$id/statement").body()

    suspend fun sendPayment(request: PaymentRequest): PaymentResult {
        val response = client.post("$baseUrl/api/v1/payments") {
            contentType(ContentType.Application.Json)
            header("Idempotency-Key", request.idempotencyKey)
            setBody(request)
        }
        if (response.status.value !in 200..299) {
            val detail = runCatching { response.bodyAsText() }.getOrNull().orEmpty().trim()
            val suffix = if (detail.isNotEmpty()) ": $detail" else ""
            throw HttpStatusException(
                statusCode = response.status.value,
                message = "HTTP ${response.status.value}$suffix",
            )
        }
        return response.body()
    }

    companion object {
        val baseUrl: String get() = apiBaseUrl()
    }
}

expect fun apiBaseUrl(): String
