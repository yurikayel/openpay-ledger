package com.openpay.ledger.backend.security

import com.openpay.ledger.backend.ApiError
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.http.HttpStatusCode
import org.slf4j.Logger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

enum class AdminAuthMode {
    API_KEY,
    JWT,
    API_KEY_OR_JWT,
    INSECURE_DEV,
    FAIL_CLOSED,
}

data class AdminAuthConfig(
    val apiKey: String? = null,
    val allowInsecureAdmin: Boolean = false,
    val jwt: JwtAuthConfig = JwtAuthConfig(),
) {
    val normalizedApiKey: String?
        get() = apiKey?.trim()?.takeIf { it.isNotEmpty() }

    val mode: AdminAuthMode
        get() = when {
            normalizedApiKey != null && jwt.enabled -> AdminAuthMode.API_KEY_OR_JWT
            normalizedApiKey != null -> AdminAuthMode.API_KEY
            jwt.enabled -> AdminAuthMode.JWT
            allowInsecureAdmin -> AdminAuthMode.INSECURE_DEV
            else -> AdminAuthMode.FAIL_CLOSED
        }

    fun logStartupPolicy(logger: Logger) {
        when (mode) {
            AdminAuthMode.API_KEY ->
                logger.info("Admin API key authentication enabled ({}).", AdminAuth.HEADER_ADMIN_API_KEY)
            AdminAuthMode.JWT ->
                logJwtEnabled(logger, "Admin JWT Bearer authentication enabled ({}).")
            AdminAuthMode.API_KEY_OR_JWT -> {
                logger.info("Admin API key authentication enabled ({}).", AdminAuth.HEADER_ADMIN_API_KEY)
                logJwtEnabled(logger, "Admin JWT Bearer authentication also enabled ({}).")
            }
            AdminAuthMode.INSECURE_DEV ->
                logger.warn(
                    "Admin auth running in INSECURE DEV mode ({}=true; {}, {}, and {} are unset). Do not use in production.",
                    ENV_ALLOW_INSECURE_ADMIN,
                    ENV_ADMIN_API_KEY,
                    JwtAuthConfig.ENV_JWT_SECRET,
                    JwtAuthConfig.ENV_JWT_JWKS_URL,
                )
            AdminAuthMode.FAIL_CLOSED ->
                logger.warn(
                    "{}, {}, and {} are unset and {} is not true; administrative endpoints will fail closed (HTTP 503).",
                    ENV_ADMIN_API_KEY,
                    JwtAuthConfig.ENV_JWT_SECRET,
                    JwtAuthConfig.ENV_JWT_JWKS_URL,
                    ENV_ALLOW_INSECURE_ADMIN,
                )
        }
    }

    private fun logJwtEnabled(logger: Logger, message: String) {
        logger.info(message, JwtAuth.HEADER_AUTHORIZATION)
        if (jwt.normalizedJwksUrl != null) {
            logger.info("Admin JWT RS256 verification enabled via {} (cacheTtl={}s).", JwtAuthConfig.ENV_JWT_JWKS_URL, jwt.jwksCacheTtlSeconds)
        }
        val secretBytes = jwt.normalizedSecret?.toByteArray(StandardCharsets.UTF_8)?.size ?: 0
        if (secretBytes in 1 until JwtAuthConfig.RECOMMENDED_MIN_SECRET_BYTES) {
            logger.warn(
                "{} is shorter than the recommended {} bytes for HS256.",
                JwtAuthConfig.ENV_JWT_SECRET,
                JwtAuthConfig.RECOMMENDED_MIN_SECRET_BYTES,
            )
        }
    }

    companion object {
        const val ENV_ADMIN_API_KEY = "OPENPAY_ADMIN_API_KEY"
        const val ENV_ALLOW_INSECURE_ADMIN = "OPENPAY_ALLOW_INSECURE_ADMIN"

        fun fromEnv(env: Map<String, String> = System.getenv()): AdminAuthConfig = AdminAuthConfig(
            apiKey = env[ENV_ADMIN_API_KEY]?.trim()?.takeIf { it.isNotEmpty() },
            allowInsecureAdmin = env[ENV_ALLOW_INSECURE_ADMIN].equals("true", ignoreCase = true),
            jwt = JwtAuthConfig.fromEnv(env),
        )
    }
}

sealed interface AdminAuthResult {
    data class Authorized(val actor: String) : AdminAuthResult
    data class Rejected(val status: HttpStatusCode, val message: String) : AdminAuthResult
}

object AdminAuth {
    const val HEADER_ADMIN_API_KEY = "X-Admin-Api-Key"
    const val HEADER_ADMIN_ACTOR = "X-Admin-Actor"
    const val ACTOR_API_KEY = "admin:api-key"
    const val ACTOR_JWT = "admin:jwt"
    const val ACTOR_INSECURE_DEV = "admin:insecure-dev"
    const val MAX_ACTOR_LENGTH = 64

    private val UNSAFE_ACTOR_CHARS = Regex("[^A-Za-z0-9._:@-]")

    fun evaluate(
        config: AdminAuthConfig,
        providedKey: String?,
        rawActorHeader: String?,
        authorizationHeader: String? = null,
        clock: () -> Long = JwtAuth::defaultClock,
        jwksCache: JwksKeyCache? = null,
    ): AdminAuthResult = when (config.mode) {
        AdminAuthMode.FAIL_CLOSED -> AdminAuthResult.Rejected(
            status = HttpStatusCode.ServiceUnavailable,
            message = "Admin authentication is not configured",
        )
        AdminAuthMode.INSECURE_DEV -> AdminAuthResult.Authorized(
            actor = formatActor(ACTOR_INSECURE_DEV, rawActorHeader),
        )
        AdminAuthMode.API_KEY -> evaluateApiKey(
            expectedKey = config.normalizedApiKey.orEmpty(),
            providedKey = providedKey,
            rawActorHeader = rawActorHeader,
        )
        AdminAuthMode.JWT -> evaluateBearerJwt(
            jwtConfig = config.jwt,
            authorizationHeader = authorizationHeader,
            clock = clock,
            jwksCache = jwksCache,
        )
        AdminAuthMode.API_KEY_OR_JWT -> evaluateApiKeyOrJwt(
            config = config,
            providedKey = providedKey,
            rawActorHeader = rawActorHeader,
            authorizationHeader = authorizationHeader,
            clock = clock,
            jwksCache = jwksCache,
        )
    }

    /**
     * Compares SHA-256 digests of expected and provided keys with [MessageDigest.isEqual]
     * to avoid leaking key contents or length via timing differences.
     */
    fun verifyApiKey(expectedKey: String, providedKey: String): Boolean {
        if (expectedKey.isEmpty()) return false
        return MessageDigest.isEqual(sha256(expectedKey), sha256(providedKey))
    }

    fun formatActor(baseActor: String, rawActorHeader: String?): String {
        val cleaned = rawActorHeader
            ?.trim()
            ?.replace(UNSAFE_ACTOR_CHARS, "")
            ?.takeIf { it.isNotEmpty() }
            ?: return baseActor
        val combined = "$baseActor:$cleaned"
        return if (combined.length <= MAX_ACTOR_LENGTH) combined else combined.substring(0, MAX_ACTOR_LENGTH)
    }

    private fun evaluateApiKeyOrJwt(
        config: AdminAuthConfig,
        providedKey: String?,
        rawActorHeader: String?,
        authorizationHeader: String?,
        clock: () -> Long,
        jwksCache: JwksKeyCache?,
    ): AdminAuthResult = when {
        !providedKey.isNullOrBlank() -> evaluateApiKey(
            expectedKey = config.normalizedApiKey.orEmpty(),
            providedKey = providedKey,
            rawActorHeader = rawActorHeader,
        )
        !authorizationHeader.isNullOrBlank() -> evaluateBearerJwt(
            jwtConfig = config.jwt,
            authorizationHeader = authorizationHeader,
            clock = clock,
            jwksCache = jwksCache,
        )
        else -> AdminAuthResult.Rejected(
            status = HttpStatusCode.Unauthorized,
            message = "Missing $HEADER_ADMIN_API_KEY or ${JwtAuth.HEADER_AUTHORIZATION} Bearer token",
        )
    }

    private fun evaluateBearerJwt(
        jwtConfig: JwtAuthConfig,
        authorizationHeader: String?,
        clock: () -> Long,
        jwksCache: JwksKeyCache?,
    ): AdminAuthResult {
        if (authorizationHeader.isNullOrBlank()) {
            return AdminAuthResult.Rejected(
                status = HttpStatusCode.Unauthorized,
                message = "Missing ${JwtAuth.HEADER_AUTHORIZATION} Bearer token",
            )
        }
        val token = JwtAuth.extractBearerToken(authorizationHeader)
            ?: return AdminAuthResult.Rejected(
                status = HttpStatusCode.Unauthorized,
                message = "Invalid ${JwtAuth.HEADER_AUTHORIZATION} header scheme",
            )
        return when (val result = JwtAuth.verify(token, jwtConfig, jwksCache, clock)) {
            is JwtVerificationResult.Valid ->
                AdminAuthResult.Authorized(actor = formatActor(ACTOR_JWT, result.claims.subject))
            is JwtVerificationResult.Rejected ->
                AdminAuthResult.Rejected(status = result.status, message = result.message)
        }
    }

    private fun evaluateApiKey(
        expectedKey: String,
        providedKey: String?,
        rawActorHeader: String?,
    ): AdminAuthResult {
        if (providedKey.isNullOrBlank()) {
            return AdminAuthResult.Rejected(
                status = HttpStatusCode.Unauthorized,
                message = "Missing $HEADER_ADMIN_API_KEY header",
            )
        }
        if (!verifyApiKey(expectedKey, providedKey)) {
            return AdminAuthResult.Rejected(
                status = HttpStatusCode.Forbidden,
                message = "Invalid $HEADER_ADMIN_API_KEY header",
            )
        }
        return AdminAuthResult.Authorized(
            actor = formatActor(ACTOR_API_KEY, rawActorHeader),
        )
    }

    private fun sha256(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
}

suspend fun ApplicationCall.authorizeAdmin(
    config: AdminAuthConfig,
    jwtClock: () -> Long = JwtAuth::defaultClock,
    jwksCache: JwksKeyCache? = null,
): String? =
    when (
        val result = AdminAuth.evaluate(
            config = config,
            providedKey = request.headers[AdminAuth.HEADER_ADMIN_API_KEY],
            rawActorHeader = request.headers[AdminAuth.HEADER_ADMIN_ACTOR],
            authorizationHeader = request.headers[JwtAuth.HEADER_AUTHORIZATION],
            clock = jwtClock,
            jwksCache = jwksCache,
        )
    ) {
        is AdminAuthResult.Authorized -> result.actor
        is AdminAuthResult.Rejected -> {
            respond(result.status, ApiError(result.message))
            null
        }
    }
