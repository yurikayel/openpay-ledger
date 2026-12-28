package com.openpay.ledger.backend.webhook

import com.openpay.ledger.backend.model.OutboxEventDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking

/**
 * HTTP webhook transport backed by Ktor Client.
 * Signs deliveries with the `X-OpenPay-Signature` header (`sha256=<hex>`).
 */
class KtorWebhookTransport(
    private val targetUrl: String,
    private val httpClient: HttpClient,
    private val ownsClient: Boolean = false,
) : WebhookTransport, AutoCloseable {
    companion object {
        const val HEADER_SIGNATURE = "X-OpenPay-Signature"
        const val HEADER_EVENT_ID = "X-OpenPay-Event-Id"
        const val HEADER_EVENT_TYPE = "X-OpenPay-Event-Type"
        const val DEFAULT_TIMEOUT_MS = 5_000L

        fun create(targetUrl: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): KtorWebhookTransport {
            require(targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                "targetUrl must use http:// or https://"
            }
            require(timeoutMs > 0) { "timeoutMs must be positive" }
            val client = HttpClient(CIO) {
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = timeoutMs
                    requestTimeoutMillis = timeoutMs
                    socketTimeoutMillis = timeoutMs
                }
            }
            return KtorWebhookTransport(targetUrl = targetUrl, httpClient = client, ownsClient = true)
        }
    }

    override fun post(event: OutboxEventDto, signatureHeader: String): WebhookDeliveryResult = runBlocking {
        val response = httpClient.post(targetUrl) {
            contentType(ContentType.Application.Json)
            header(HEADER_SIGNATURE, signatureHeader)
            header(HEADER_EVENT_ID, event.id)
            header(HEADER_EVENT_TYPE, event.eventType)
            setBody(event.payload)
        }
        val code = response.status.value
        if (response.status.isSuccess()) {
            WebhookDeliveryResult(success = true, statusCode = code)
        } else {
            WebhookDeliveryResult(
                success = false,
                statusCode = code,
                errorMessage = response.status.description.ifBlank { "Unexpected HTTP status" },
            )
        }
    }

    override fun close() {
        if (ownsClient) {
            httpClient.close()
        }
    }
}
