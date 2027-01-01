package com.openpay.ledger.backend.security

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class JwtAuthConfig(
    val secret: String? = null,
    val issuer: String? = null,
    val audience: String? = null,
    val requiredScope: String = DEFAULT_REQUIRED_SCOPE,
    val jwksUrl: String? = null,
    val jwksCacheTtlSeconds: Long = JwksKeyCache.DEFAULT_CACHE_TTL_SECONDS,
) {
    val normalizedSecret: String?
        get() = secret?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedIssuer: String?
        get() = issuer?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedAudience: String?
        get() = audience?.trim()?.takeIf { it.isNotEmpty() }

    val normalizedJwksUrl: String?
        get() = jwksUrl?.trim()?.takeIf { it.isNotEmpty() }

    val enabled: Boolean
        get() = normalizedSecret != null || normalizedJwksUrl != null

    companion object {
        const val ENV_JWT_SECRET = "OPENPAY_JWT_SECRET"
        const val ENV_JWT_ISSUER = "OPENPAY_JWT_ISSUER"
        const val ENV_JWT_AUDIENCE = "OPENPAY_JWT_AUDIENCE"
        const val ENV_JWT_JWKS_URL = "OPENPAY_JWT_JWKS_URL"
        const val DEFAULT_REQUIRED_SCOPE = "ledger:admin"
        const val RECOMMENDED_MIN_SECRET_BYTES = 32

        fun fromEnv(env: Map<String, String> = System.getenv()): JwtAuthConfig = JwtAuthConfig(
            secret = env[ENV_JWT_SECRET]?.trim()?.takeIf { it.isNotEmpty() },
            issuer = env[ENV_JWT_ISSUER]?.trim()?.takeIf { it.isNotEmpty() },
            audience = env[ENV_JWT_AUDIENCE]?.trim()?.takeIf { it.isNotEmpty() },
            jwksUrl = env[ENV_JWT_JWKS_URL]?.trim()?.takeIf { it.isNotEmpty() },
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
 * Pure-JDK OAuth2/OIDC JWT Bearer verifier supporting HS256 (shared secret) and RS256 (JWKS)
 * with zero external dependencies.
 *
 * Security invariants:
 * - Strictly pins `alg` to `"HS256"` (only when `secret` is configured) or `"RS256"` (only when
 *   a JWKS source is configured), rejecting `"none"`, missing `alg`, and HMAC-vs-RSA confusion.
 * - Verifies HMAC-SHA256 with constant-time [MessageDigest.isEqual] and RSA with `SHA256withRSA`
 *   before trusting claims.
 * - Requires numeric `exp` claim; validates optional `nbf`, configured `iss`, and configured `aud`.
 * - Enforces required scope (`ledger:admin` by default) with HTTP 403 when missing.
 * - Never includes raw tokens, secrets, keys, or decoded claims in error messages or logs.
 */
object JwtAuth {
    const val HEADER_AUTHORIZATION = "Authorization"
    const val ALGORITHM_HS256 = "HS256"
    const val ALGORITHM_RS256 = "RS256"
    private const val HMAC_SHA256 = "HmacSHA256"
    private const val RSA_SHA256 = "SHA256withRSA"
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

    private data class ParsedJwt(
        val signingInput: String,
        val encodedPayload: String,
        val header: JsonObject,
        val alg: String,
        val providedSig: ByteArray,
    )

    private sealed interface JwtParseResult {
        data class Ok(val jwt: ParsedJwt) : JwtParseResult
        data class Failed(val rejection: JwtVerificationResult.Rejected) : JwtParseResult
    }

    fun verify(
        token: String,
        config: JwtAuthConfig,
        jwksCache: JwksKeyCache? = null,
        clock: () -> Long = ::defaultClock,
    ): JwtVerificationResult {
        if (!config.enabled && jwksCache == null) {
            return reject(HttpStatusCode.ServiceUnavailable, "JWT authentication is not configured")
        }
        val jwt = when (val parsed = parseJwtEnvelope(token)) {
            is JwtParseResult.Ok -> parsed.jwt
            is JwtParseResult.Failed -> return parsed.rejection
        }
        val nowEpochSeconds = clock()
        verifySignature(jwt.alg, jwt.header, jwt.signingInput, jwt.providedSig, config, jwksCache, nowEpochSeconds)
            ?.let { return it }
        val payload = parseJsonObject(decodeBase64Url(jwt.encodedPayload))
            ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token payload")
        return validateClaims(payload, config, nowEpochSeconds)
    }

    private fun parseJwtEnvelope(token: String): JwtParseResult {
        val parts = splitAndValidateParts(token)
            ?: return JwtParseResult.Failed(reject(HttpStatusCode.Unauthorized, "Malformed bearer token"))
        val (encodedHeader, encodedPayload, encodedSignature) = parts
        val header = parseJsonObject(decodeBase64Url(encodedHeader))
            ?: return JwtParseResult.Failed(reject(HttpStatusCode.Unauthorized, "Malformed bearer token header"))
        val alg = extractValidatedAlgorithm(header)
            ?: return JwtParseResult.Failed(reject(HttpStatusCode.Unauthorized, "Unsupported bearer token algorithm"))
        val providedSig = decodeBase64Url(encodedSignature)
            ?: return JwtParseResult.Failed(reject(HttpStatusCode.Unauthorized, "Malformed bearer token signature"))
        return JwtParseResult.Ok(ParsedJwt("$encodedHeader.$encodedPayload", encodedPayload, header, alg, providedSig))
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

    internal fun verifyRsaSha256(
        signingInput: String,
        providedSignature: ByteArray,
        publicKey: RSAPublicKey,
    ): Boolean {
        val expectedBytes = (publicKey.modulus.bitLength() + 7) / 8
        if (providedSignature.size != expectedBytes) return false
        return try {
            val verifier = Signature.getInstance(RSA_SHA256)
            verifier.initVerify(publicKey)
            verifier.update(signingInput.toByteArray(StandardCharsets.US_ASCII))
            verifier.verify(providedSignature)
        } catch (_: Exception) {
            false
        }
    }

    private fun verifySignature(
        alg: String,
        header: JsonObject,
        signingInput: String,
        providedSig: ByteArray,
        config: JwtAuthConfig,
        jwksCache: JwksKeyCache?,
        nowEpochSeconds: Long,
    ): JwtVerificationResult.Rejected? = when (alg) {
        ALGORITHM_HS256 -> verifyHs256Signature(signingInput, providedSig, config.normalizedSecret)
        ALGORITHM_RS256 -> verifyRs256Signature(header, signingInput, providedSig, jwksCache, nowEpochSeconds)
        else -> reject(HttpStatusCode.Unauthorized, "Unsupported bearer token algorithm")
    }

    private fun verifyHs256Signature(
        signingInput: String,
        providedSig: ByteArray,
        secret: String?,
    ): JwtVerificationResult.Rejected? {
        if (secret == null) {
            return reject(HttpStatusCode.Unauthorized, "Unsupported bearer token algorithm")
        }
        return if (verifyHmacSha256(signingInput, providedSig, secret)) {
            null
        } else {
            reject(HttpStatusCode.Unauthorized, "Invalid bearer token signature")
        }
    }

    private fun verifyRs256Signature(
        header: JsonObject,
        signingInput: String,
        providedSig: ByteArray,
        jwksCache: JwksKeyCache?,
        nowEpochSeconds: Long,
    ): JwtVerificationResult.Rejected? {
        if (jwksCache == null) {
            return reject(HttpStatusCode.Unauthorized, "Unsupported bearer token algorithm")
        }
        val kidElement = header["kid"]
        val kid = if (kidElement != null) {
            kidElement.asStrictString()?.takeIf { it.isNotEmpty() }
                ?: return reject(HttpStatusCode.Unauthorized, "Malformed bearer token header")
        } else {
            null
        }
        val publicKey = when (val lookup = jwksCache.resolveKey(kid, nowEpochSeconds)) {
            is JwksLookupResult.Found -> lookup.key
            JwksLookupResult.NotFound ->
                return reject(HttpStatusCode.Unauthorized, "Unknown bearer token signing key")
            JwksLookupResult.Unavailable ->
                return reject(HttpStatusCode.ServiceUnavailable, "JWT signing keys unavailable")
        }
        return if (verifyRsaSha256(signingInput, providedSig, publicKey)) {
            null
        } else {
            reject(HttpStatusCode.Unauthorized, "Invalid bearer token signature")
        }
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

    private fun extractValidatedAlgorithm(header: JsonObject): String? {
        val alg = header["alg"].asStrictString() ?: return null
        if (alg != ALGORITHM_HS256 && alg != ALGORITHM_RS256) return null
        val typElement = header["typ"] ?: return alg
        val typ = typElement.asStrictString() ?: return null
        val validTyp = typ.equals("JWT", ignoreCase = true) || typ.equals("at+jwt", ignoreCase = true)
        return if (validTyp) alg else null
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

    private fun parseScopes(scopeElement: JsonElement?): Set<String> {
        val raw = scopeElement.asStrictString() ?: return emptySet()
        return raw.split(' ').filter { it.isNotEmpty() }.toSet()
    }

    private fun JsonElement?.asStrictString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun JsonElement?.asStrictLong(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    private fun reject(status: HttpStatusCode, message: String): JwtVerificationResult.Rejected =
        JwtVerificationResult.Rejected(status = status, message = message)
}
