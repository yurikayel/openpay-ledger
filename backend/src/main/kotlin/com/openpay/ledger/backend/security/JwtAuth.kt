package com.openpay.ledger.backend.security

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class JwtAuthConfig(
    val secret: String? = null,
    val issuer: String? = null,
    val audience: String? = null,
    val requiredScope: String = DEFAULT_REQUIRED_SCOPE,
) {
    val normalizedSecret: String?
        get() = secret?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedIssuer: String?
        get() = issuer?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedAudience: String?
        get() = audience?.trim()?.takeIf { it.isNotEmpty() }

    val enabled: Boolean
        get() = normalizedSecret != null

    companion object {
        const val ENV_JWT_SECRET = "OPENPAY_JWT_SECRET"
        const val ENV_JWT_ISSUER = "OPENPAY_JWT_ISSUER"
        const val ENV_JWT_AUDIENCE = "OPENPAY_JWT_AUDIENCE"
        const val DEFAULT_REQUIRED_SCOPE = "ledger:admin"
        const val RECOMMENDED_MIN_SECRET_BYTES = 32

        fun fromEnv(env: Map<String, String> = System.getenv()): JwtAuthConfig = JwtAuthConfig(
            secret = env[ENV_JWT_SECRET]?.trim()?.takeIf { it.isNotEmpty() },
            issuer = env[ENV_JWT_ISSUER]?.trim()?.takeIf { it.isNotEmpty() },
            audience = env[ENV_JWT_AUDIENCE]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

data class VerifiedJwtClaims(
    val subject: String?,
    val scopes: Set<String>,
)

sealed interface JwtVerificationResult {
    data class Valid(val claims: VerifiedJwtClaims) : JwtVerificationResult
    data class Rejected(val status: HttpStatusCode, val message: String) : JwtVerificationResult
}

/**
 * Pure-JDK OAuth2/OIDC-compatible HS256 JWT Bearer verifier with zero external dependencies.
 *
 * Security invariants:
 * - Pins `alg` strictly to `"HS256"` (rejecting `"none"`, other algorithms, and missing `alg`).
 * - Verifies HMAC-SHA256 signature with constant-time [MessageDigest.isEqual] before trusting claims.
 * - Requires numeric `exp` claim; validates optional `nbf`, configured `iss`, and configured `aud`.
 * - Enforces required scope (`ledger:admin` by default) with HTTP 403 when missing.
 * - Never includes raw tokens, secrets, or decoded claims in error messages or logs.
 */
object JwtAuth {
    const val HEADER_AUTHORIZATION = "Authorization"
    const val ALGORITHM_HS256 = "HS256"
    private const val HMAC_SHA256 = "HmacSHA256"
    private const val HS256_SIGNATURE_BYTES = 32
    private const val BEARER_PREFIX = "Bearer "
    private val BASE64URL_PATTERN = Regex("^[A-Za-z0-9_-]+$")
    private val urlDecoder = Base64.getUrlDecoder()
    private val json = Json { ignoreUnknownKeys = true }

    fun defaultClock(): Long = System.currentTimeMillis() / 1000L

    fun extractBearerToken(authorizationHeader: String?): String? {
        if (authorizationHeader.isNullOrBlank()) return null
        if (!authorizationHeader.startsWith(BEARER_PREFIX, ignoreCase = true)) return null
        val token = authorizationHeader.substring(BEARER_PREFIX.length)
        if (token.isEmpty() || token.any { it.isWhitespace() }) return null
        return token
    }

    fun verify(
        token: String,
        config: JwtAuthConfig,
        clock: () -> Long = ::defaultClock,
    ): JwtVerificationResult {
        val secret = config.normalizedSecret
            ?: return reject(HttpStatusCode.ServiceUnavailable, "JWT authentication is not configured")
        val parts = splitAndValidateParts(token)
            ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token")
        val (encodedHeader, encodedPayload, encodedSignature) = parts

        val header = parseJsonObject(decodeBase64Url(encodedHeader))
            ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token header")
        if (!isValidHs256Header(header)) {
            return reject(HttpStatusCode.Unauthorized, "Unsupported bearer token algorithm")
        }

        val providedSig = decodeBase64Url(encodedSignature)
            ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token signature")
        if (!verifyHmacSha256("$encodedHeader.$encodedPayload", providedSig, secret)) {
            return reject(HttpStatusCode.Unauthorized, "Invalid bearer token signature")
        }

        val payload = parseJsonObject(decodeBase64Url(encodedPayload))
            ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token payload")
        return validateClaims(payload, config, clock())
    }

    internal fun verifyHmacSha256(signingInput: String, providedSignature: ByteArray, secret: String): Boolean {
        if (providedSignature.size != HS256_SIGNATURE_BYTES) return false
        val expected = computeHmacSha256(signingInput, secret)
        return MessageDigest.isEqual(expected, providedSignature)
    }

    internal fun computeHmacSha256(signingInput: String, secret: String): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), HMAC_SHA256))
        return mac.doFinal(signingInput.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun splitAndValidateParts(token: String): Triple<String, String, String>? {
        val segments = token.split('.')
        if (segments.size != 3) return null
        if (segments.any { !BASE64URL_PATTERN.matches(it) }) return null
        return Triple(segments[0], segments[1], segments[2])
    }

    private fun decodeBase64Url(segment: String): ByteArray? = try {
        urlDecoder.decode(segment)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parseJsonObject(bytes: ByteArray?): JsonObject? {
        if (bytes == null) return null
        return try {
            val element = json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8))
            element as? JsonObject
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidHs256Header(header: JsonObject): Boolean {
        val alg = header["alg"].asStrictString() ?: return false
        if (alg != ALGORITHM_HS256) return false
        val typElement = header["typ"] ?: return true
        val typ = typElement.asStrictString() ?: return false
        return typ.equals("JWT", ignoreCase = true) || typ.equals("at+jwt", ignoreCase = true)
    }

    private fun validateClaims(
        payload: JsonObject,
        config: JwtAuthConfig,
        nowEpochSeconds: Long,
    ): JwtVerificationResult {
        val exp = payload["exp"].asStrictLong()
            ?: return reject(HttpStatusCode.Unauthorized, "Bearer token missing valid exp claim")
        if (nowEpochSeconds >= exp) {
            return reject(HttpStatusCode.Unauthorized, "Bearer token expired")
        }
        validateNotBefore(payload, nowEpochSeconds)?.let { return it }
        validateIssuer(payload, config.normalizedIssuer)?.let { return it }
        validateAudience(payload, config.normalizedAudience)?.let { return it }

        val scopes = parseScopes(payload["scope"])
        if (config.requiredScope !in scopes) {
            return reject(
                HttpStatusCode.Forbidden,
                "Insufficient bearer token scope; requires ${config.requiredScope}",
            )
        }
        val subject = payload["sub"].asStrictString()?.trim()?.takeIf { it.isNotEmpty() }
        return JwtVerificationResult.Valid(VerifiedJwtClaims(subject = subject, scopes = scopes))
    }

    private fun validateNotBefore(payload: JsonObject, nowEpochSeconds: Long): JwtVerificationResult.Rejected? {
        val nbfElement = payload["nbf"] ?: return null
        val nbf = nbfElement.asStrictLong()
            ?: return reject(HttpStatusCode.Unauthorized, "Bearer token has invalid nbf claim")
        return if (nowEpochSeconds < nbf) {
            reject(HttpStatusCode.Unauthorized, "Bearer token not yet valid")
        } else {
            null
        }
    }

    private fun validateIssuer(payload: JsonObject, expectedIssuer: String?): JwtVerificationResult.Rejected? {
        if (expectedIssuer == null) return null
        val actualIssuer = payload["iss"].asStrictString()
        return if (actualIssuer != expectedIssuer) {
            reject(HttpStatusCode.Unauthorized, "Bearer token issuer mismatch")
        } else {
            null
        }
    }

    private fun validateAudience(payload: JsonObject, expectedAudience: String?): JwtVerificationResult.Rejected? {
        if (expectedAudience == null) return null
        val audElement = payload["aud"]
            ?: return reject(HttpStatusCode.Unauthorized, "Bearer token audience mismatch")
        val matches = when (audElement) {
            is JsonPrimitive -> audElement.isString && audElement.content == expectedAudience
            is JsonArray -> audElement.any { it.asStrictString() == expectedAudience }
            else -> false
        }
        return if (!matches) {
            reject(HttpStatusCode.Unauthorized, "Bearer token audience mismatch")
        } else {
            null
        }
    }

    private fun parseScopes(scopeElement: kotlinx.serialization.json.JsonElement?): Set<String> {
        val raw = scopeElement.asStrictString() ?: return emptySet()
        return raw.split(' ').filter { it.isNotEmpty() }.toSet()
    }

    private fun kotlinx.serialization.json.JsonElement?.asStrictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun kotlinx.serialization.json.JsonElement?.asStrictLong(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    private fun reject(status: HttpStatusCode, message: String): JwtVerificationResult.Rejected =
        JwtVerificationResult.Rejected(status = status, message = message)
}
