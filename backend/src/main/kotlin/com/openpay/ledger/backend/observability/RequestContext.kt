package com.openpay.ledger.backend.observability

import io.ktor.http.Headers
import java.util.UUID

/**
 * Strict correlation ID validation and safe structured access-log formatting.
 * Rejects control characters, whitespace, and oversized headers to prevent log injection.
 */
object RequestId {
    const val HEADER_NAME = "X-Request-Id"
    const val MDC_KEY = "requestId"

    private val VALID_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
    private val CONTROL_CHARS = Regex("[\\p{Cntrl}]")

    fun isValid(value: String?): Boolean = value != null && VALID_PATTERN.matches(value)

    fun sanitizeOrNull(raw: String?): String? = raw?.takeIf(::isValid)

    fun extractFromHeaders(headers: Headers): String? {
        val values = headers.getAll(HEADER_NAME) ?: return null
        return sanitizeOrNull(values.singleOrNull())
    }

    fun resolve(raw: String?, generator: () -> String = { UUID.randomUUID().toString() }): String =
        sanitizeOrNull(raw) ?: generator()

    fun formatAccessLog(
        requestId: String?,
        method: String,
        path: String,
        status: Int?,
        durationMs: Long?,
    ): String {
        val safeId = sanitizeOrNull(requestId) ?: "none"
        val safeMethod = method.replace(CONTROL_CHARS, "")
        val safePath = path.replace(CONTROL_CHARS, "_")
        val safeStatus = status ?: -1
        val safeDuration = durationMs ?: -1L
        return "requestId=$safeId method=$safeMethod path=$safePath status=$safeStatus durationMs=$safeDuration"
    }
}
