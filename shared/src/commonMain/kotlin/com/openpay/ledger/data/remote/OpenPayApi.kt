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
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import me.tatarka.inject.annotations.Inject

class HttpStatusException(
    val statusCode: Int,
    override val message: String,
    val retryAfterSeconds: Long? = null,
) : Exception(message)

internal fun parseRetryAfterSeconds(raw: String?): Long? =
    raw?.trim()?.toLongOrNull()?.takeIf { it > 0L }

private fun buildHttpErrorMessage(
    statusCode: Int,
    detail: String,
    retryAfterSeconds: Long?,
): String {
    val retryHint = if (retryAfterSeconds != null) " (retry after ${retryAfterSeconds}s)" else ""
    val detailSuffix = if (detail.isNotEmpty()) ": $detail" else ""
    return "HTTP $statusCode$retryHint$detailSuffix"
}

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
            val retryAfterSeconds = parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter])
            throw HttpStatusException(
                statusCode = response.status.value,
                message = buildHttpErrorMessage(response.status.value, detail, retryAfterSeconds),
                retryAfterSeconds = retryAfterSeconds,
            )
        }
        return response.body()
    }

    companion object {
        val baseUrl: String get() = apiBaseUrl()
    }
}

expect fun apiBaseUrl(): String
