package com.openpay.ledger.backend.security

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.util.Base64

class JwksFetchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class JwksKeySet(
    val keysByKid: Map<String, RSAPublicKey>,
    val unkeyedKeys: List<RSAPublicKey>,
    val fetchedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
)

sealed interface JwksLookupResult {
    data class Found(val key: RSAPublicKey) : JwksLookupResult
    data object NotFound : JwksLookupResult
    data object Unavailable : JwksLookupResult
}

/**
 * Thread-safe, bounded-TTL cache of RSA public signing keys parsed from an OIDC JWKS document.
 *
 * Security invariants:
 * - Only accepts RSA (`kty: "RSA"`) signing keys (`use` absent or `"sig"`, `alg` absent or `"RS256"`).
 * - Enforces a minimum 2048-bit modulus and odd public exponent >= 3.
 * - On an unknown `kid`, performs at most one cache refresh per lookup call (honoring [minRefreshIntervalSeconds]
 *   when configured).
 * - Fails closed when the cache is empty or expired and the JWKS source cannot be fetched.
 */
class JwksKeyCache(
    private val fetcher: () -> String,
    private val cacheTtlSeconds: Long = DEFAULT_CACHE_TTL_SECONDS,
    private val minRefreshIntervalSeconds: Long = 0L,
) {
    private val lock = Any()

    @Volatile
    private var snapshot: JwksKeySet? = null

    init {
        require(cacheTtlSeconds in 1L..MAX_CACHE_TTL_SECONDS) {
            "JWKS cache TTL must be between 1 and $MAX_CACHE_TTL_SECONDS seconds"
        }
        require(minRefreshIntervalSeconds >= 0L) {
            "JWKS minRefreshIntervalSeconds must be non-negative"
        }
    }

    fun resolveKey(kid: String?, nowEpochSeconds: Long): JwksLookupResult = synchronized(lock) {
        val current = snapshot
        if (current == null || nowEpochSeconds >= current.expiresAtEpochSeconds) {
            val refreshed = refreshLocked(nowEpochSeconds) ?: return JwksLookupResult.Unavailable
            return lookupIn(refreshed, kid)
        }
        val directHit = findKey(current, kid)
        if (directHit != null) return JwksLookupResult.Found(directHit)

        if (!canRefreshNow(current, nowEpochSeconds)) return JwksLookupResult.NotFound
        val refreshed = refreshLocked(nowEpochSeconds) ?: return JwksLookupResult.NotFound
        return lookupIn(refreshed, kid)
    }

    private fun canRefreshNow(current: JwksKeySet, nowEpochSeconds: Long): Boolean =
        minRefreshIntervalSeconds == 0L || (nowEpochSeconds - current.fetchedAtEpochSeconds) >= minRefreshIntervalSeconds

    private fun refreshLocked(nowEpochSeconds: Long): JwksKeySet? = try {
        val rawJson = fetcher()
        val parsed = parseJwks(rawJson, nowEpochSeconds, cacheTtlSeconds)
        snapshot = parsed
        parsed
    } catch (_: RuntimeException) {
        null
    }

    private fun lookupIn(keySet: JwksKeySet, kid: String?): JwksLookupResult =
        findKey(keySet, kid)?.let { JwksLookupResult.Found(it) } ?: JwksLookupResult.NotFound

    private fun findKey(keySet: JwksKeySet, kid: String?): RSAPublicKey? {
        if (kid != null) return keySet.keysByKid[kid]
        if (keySet.unkeyedKeys.size == 1 && keySet.keysByKid.isEmpty()) return keySet.unkeyedKeys.single()
        if (keySet.unkeyedKeys.isEmpty() && keySet.keysByKid.size == 1) return keySet.keysByKid.values.single()
        return null
    }

    companion object {
        const val DEFAULT_CACHE_TTL_SECONDS = 300L
        const val MAX_CACHE_TTL_SECONDS = 86_400L
        const val MIN_RSA_MODULUS_BITS = 2048
        const val MAX_JWKS_RESPONSE_BYTES = 262_144

        private val urlDecoder = Base64.getUrlDecoder()
        private val json = Json { ignoreUnknownKeys = true }
        private val rsaKeyFactory: KeyFactory by lazy { KeyFactory.getInstance("RSA") }

        fun parseJwks(rawJson: String, nowEpochSeconds: Long, cacheTtlSeconds: Long): JwksKeySet {
            val root = try {
                json.parseToJsonElement(rawJson) as? JsonObject
            } catch (ex: Exception) {
                throw JwksFetchException("Invalid JWKS JSON document", ex)
            } ?: throw JwksFetchException("JWKS document must be a JSON object")

            val keysArray = root["keys"] as? JsonArray
                ?: throw JwksFetchException("JWKS document missing keys array")

            val byKid = linkedMapOf<String, RSAPublicKey>()
            val unkeyed = mutableListOf<RSAPublicKey>()
            for (element in keysArray) {
                val jwk = element as? JsonObject ?: continue
                if (!isEligibleRsaSigningKey(jwk)) continue
                val publicKey = decodeRsaPublicKey(jwk) ?: continue
                val kid = jwk["kid"].asStrictString()?.takeIf { it.isNotEmpty() }
                if (kid != null) {
                    byKid[kid] = publicKey
                } else {
                    unkeyed += publicKey
                }
            }
            return JwksKeySet(
                keysByKid = byKid.toMap(),
                unkeyedKeys = unkeyed.toList(),
                fetchedAtEpochSeconds = nowEpochSeconds,
                expiresAtEpochSeconds = nowEpochSeconds + cacheTtlSeconds,
            )
        }

        private fun isEligibleRsaSigningKey(jwk: JsonObject): Boolean {
            if (jwk["kty"].asStrictString() != "RSA") return false
            val use = jwk["use"]?.let { it.asStrictString() ?: return false }
            if (use != null && use != "sig") return false
            val alg = jwk["alg"]?.let { it.asStrictString() ?: return false }
            return alg == null || alg == JwtAuth.ALGORITHM_RS256
        }

        private fun decodeRsaPublicKey(jwk: JsonObject): RSAPublicKey? {
            val nBytes = jwk["n"].asStrictString()?.let(::decodeBase64Url) ?: return null
            val eBytes = jwk["e"].asStrictString()?.let(::decodeBase64Url) ?: return null
            val modulus = BigInteger(1, nBytes)
            val exponent = BigInteger(1, eBytes)
            if (modulus.bitLength() < MIN_RSA_MODULUS_BITS) return null
            if (exponent < BigInteger.valueOf(3L) || !exponent.testBit(0)) return null
            return try {
                rsaKeyFactory.generatePublic(RSAPublicKeySpec(modulus, exponent)) as RSAPublicKey
            } catch (_: Exception) {
                null
            }
        }

        private fun decodeBase64Url(value: String): ByteArray? = try {
            urlDecoder.decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonElement?.asStrictString(): String? {
            val primitive = this as? JsonPrimitive ?: return null
            return if (primitive.isString) primitive.content else null
        }
    }
}

/**
 * Pure-JDK HTTP JWKS fetcher with bounded timeouts, strict scheme validation, and response size cap.
 */
class HttpJwksFetcher(
    jwksUrl: String,
    connectTimeout: Duration = Duration.ofSeconds(3),
    private val requestTimeout: Duration = Duration.ofSeconds(5),
    private val maxResponseBytes: Int = JwksKeyCache.MAX_JWKS_RESPONSE_BYTES,
) : () -> String {
    private val uri: URI = parseAndValidateUri(jwksUrl)
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun invoke(): String {
        val request = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(requestTimeout)
            .header("Accept", "application/json")
            .build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw JwksFetchException("JWKS fetch interrupted", ex)
        } catch (ex: IOException) {
            throw JwksFetchException("JWKS HTTP request failed", ex)
        }
        if (response.statusCode() !in 200..299) {
            response.body().close()
            throw JwksFetchException("JWKS endpoint returned HTTP ${response.statusCode()}")
        }
        return response.body().use { stream -> readBoundedUtf8(stream, maxResponseBytes) }
    }

    companion object {
        private fun parseAndValidateUri(rawUrl: String): URI {
            val parsed = try {
                URI.create(rawUrl.trim())
            } catch (ex: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid JWKS URL", ex)
            }
            val scheme = parsed.scheme?.lowercase()
            require(scheme == "https" || scheme == "http") {
                "JWKS URL must use http or https scheme"
            }
            require(!parsed.host.isNullOrBlank()) {
                "JWKS URL must include a host"
            }
            return parsed
        }

        private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
            val bytes = stream.readNBytes(maxBytes + 1)
            if (bytes.size > maxBytes) {
                throw JwksFetchException("JWKS response exceeded maximum allowed size ($maxBytes bytes)")
            }
            return bytes.toString(Charsets.UTF_8)
        }
    }
}
