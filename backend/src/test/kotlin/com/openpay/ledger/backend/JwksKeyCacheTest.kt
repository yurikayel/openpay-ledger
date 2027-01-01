package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.security.AdminAuthMode
import com.openpay.ledger.backend.security.JwksFetchException
import com.openpay.ledger.backend.security.JwksKeyCache
import com.openpay.ledger.backend.security.JwtAuth
import com.openpay.ledger.backend.security.JwtAuthConfig
import com.openpay.ledger.backend.security.JwtVerificationResult
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JwksKeyCacheTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private lateinit var accountId: UUID

    private val jwksConfig = JwtTestFixtures.jwksConfig
    private val jwtConfig = JwtTestFixtures.hs256Config
    private val fixedNow = JwtTestFixtures.FIXED_NOW
    private val rsaKeyPair1 = JwtTestFixtures.rsaKeyPair1
    private val rsaKeyPair2 = JwtTestFixtures.rsaKeyPair2
    private val weakRsaKeyPair = JwtTestFixtures.weakRsaKeyPair

    @BeforeTest
    fun setUpDatabase() {
        accountId = JwtTestFixtures.resetDatabase("openpay_jwks_auth")
    }

    @Test
    fun configFromEnvEnablesJwtModeWhenJwksUrlIsConfigured() {
        val parsed = AdminAuthConfig.fromEnv(
            mapOf(
                JwtAuthConfig.ENV_JWT_JWKS_URL to "  ${JwtTestFixtures.JWKS_URL}  ",
                JwtAuthConfig.ENV_JWT_ISSUER to JwtTestFixtures.ISSUER,
                JwtAuthConfig.ENV_JWT_AUDIENCE to JwtTestFixtures.AUDIENCE,
            ),
        )
        assertEquals(AdminAuthMode.JWT, parsed.mode)
        assertEquals(JwtTestFixtures.JWKS_URL, parsed.jwt.normalizedJwksUrl)
        assertNull(parsed.jwt.normalizedSecret)
        assertTrue(parsed.jwt.enabled)
    }

    @Test
    fun rs256JwtWithValidJwksPassesAndAttributesSanitizedSubInAuditLog() = testApplication {
        val fetchCount = AtomicInteger(0)
        val cache = JwksKeyCache(
            fetcher = {
                fetchCount.incrementAndGet()
                JwtTestFixtures.buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
            },
            cacheTtlSeconds = 300L,
        )
        val token = JwtTestFixtures.signRs256Jwt(
            keyPair = rsaKeyPair1,
            kid = "key-1",
            payload = JwtTestFixtures.buildPayloadJson(sub = "oidc-alice\r\n@corp"),
        )

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwksConfig),
                jwtClock = { fixedNow },
                jwksCache = cache,
            )
        }

        val reconcile = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, reconcile.status)

        val patchResp = client.patch("/api/v1/accounts/$accountId/status") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(AdminAuth.HEADER_ADMIN_ACTOR, "spoofed-header")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, patchResp.status)
        assertEquals(1, fetchCount.get(), "Expected JWKS response to be served from cache")

        val recordedActor = transaction {
            AuditEventsTable.selectAll().single()[AuditEventsTable.actor]
        }
        assertEquals("admin:jwt:oidc-alice@corp", recordedActor)
    }

    @Test
    fun jwksCacheRefreshesOnceOnUnknownKidAndExpiresAfterTtl() {
        val fetchCount = AtomicInteger(0)
        var activeJwks = JwtTestFixtures.buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
        var now = fixedNow
        val cache = JwksKeyCache(
            fetcher = {
                fetchCount.incrementAndGet()
                activeJwks
            },
            cacheTtlSeconds = 60L,
        )

        val payload = JwtTestFixtures.buildPayloadJson(sub = "oidc-user", exp = fixedNow + 600)
        val token1 = JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", payload = payload)
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token1, jwksConfig, cache) { now })
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token1, jwksConfig, cache) { now + 30 })
        assertEquals(1, fetchCount.get())

        // Rotate to key-2 before TTL expires: unknown kid triggers single refresh
        activeJwks = JwtTestFixtures.buildJwksJson("key-2" to (rsaKeyPair2.public as RSAPublicKey))
        val token2 = JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair2, kid = "key-2", payload = payload)
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token2, jwksConfig, cache) { now + 31 })
        assertEquals(2, fetchCount.get())

        // Unknown kid absent even after refresh triggers exactly one refresh and returns 401
        val unknownToken = JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair1, kid = "missing-kid", payload = payload)
        val unknownResult = assertIs<JwtVerificationResult.Rejected>(
            JwtAuth.verify(unknownToken, jwksConfig, cache) { now + 32 },
        )
        assertEquals(HttpStatusCode.Unauthorized, unknownResult.status)
        assertEquals(3, fetchCount.get())

        // Before TTL expires (refreshed at now+32 -> expires at now+92), still cached
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token2, jwksConfig, cache) { now + 32 + 59 })
        assertEquals(3, fetchCount.get())

        // After TTL expires, next call refreshes cache
        now = fixedNow + 32 + 60
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token2, jwksConfig, cache) { now })
        assertEquals(4, fetchCount.get())
    }

    @Test
    fun rs256RejectsAlgorithmConfusionTamperedSignaturesWrongClaimsAndMissingScope() {
        val jwksJson = JwtTestFixtures.buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
        val cache = JwksKeyCache(fetcher = { jwksJson }, cacheTtlSeconds = 300L)

        // Algorithm confusion: HS256 signed with JWKS JSON rejected when only JWKS is configured
        assertRejected(
            JwtTestFixtures.signJwt(secret = jwksJson),
            jwksConfig,
            cache,
            HttpStatusCode.Unauthorized,
        )
        // Algorithm confusion: RS256 token rejected when only HS256 secret is configured
        val rs256Token = JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1")
        assertRejected(rs256Token, jwtConfig, null, HttpStatusCode.Unauthorized)
        // Wrong signing key for claimed kid and alg: none
        assertRejected(JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair2, kid = "key-1"), jwksConfig, cache, HttpStatusCode.Unauthorized)
        assertRejected(JwtTestFixtures.unsignedJwt(alg = "none"), jwksConfig, cache, HttpStatusCode.Unauthorized)

        val badClaims = listOf(
            JwtTestFixtures.buildPayloadJson(sub = "oidc-user", iss = "https://other.issuer"),
            JwtTestFixtures.buildPayloadJson(sub = "oidc-user", audElement = JsonPrimitive("other-aud")),
            JwtTestFixtures.buildPayloadJson(sub = "oidc-user", exp = fixedNow - 1),
        )
        badClaims.forEach { payload ->
            assertRejected(JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", payload = payload), jwksConfig, cache, HttpStatusCode.Unauthorized)
        }

        // Valid signature but missing ledger:admin scope -> 403
        val lowScope = JwtTestFixtures.signRs256Jwt(
            keyPair = rsaKeyPair1,
            kid = "key-1",
            payload = JwtTestFixtures.buildPayloadJson(sub = "oidc-user", scope = "ledger:read"),
        )
        assertRejected(lowScope, jwksConfig, cache, HttpStatusCode.Forbidden)
    }

    @Test
    fun jwksUnavailableReturns503AndWeakOrEncryptionKeysAreIgnored() {
        val failingCache = JwksKeyCache(
            fetcher = { throw JwksFetchException("upstream timeout") },
            cacheTtlSeconds = 60L,
        )
        val token = JwtTestFixtures.signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1")
        assertRejected(token, jwksConfig, failingCache, HttpStatusCode.ServiceUnavailable)

        val mixedJwks = buildJsonObject {
            put(
                "keys",
                buildJsonArray {
                    add(JwtTestFixtures.rsaJwkObject("enc-key", rsaKeyPair1.public as RSAPublicKey, use = "enc"))
                    add(JwtTestFixtures.rsaJwkObject("weak-key", weakRsaKeyPair.public as RSAPublicKey, use = "sig"))
                    add(buildJsonObject { put("kty", JsonPrimitive("EC")); put("kid", JsonPrimitive("ec-key")) })
                },
            )
        }.toString()
        val parsed = JwksKeyCache.parseJwks(mixedJwks, fixedNow, 60L)
        assertTrue(parsed.keysByKid.isEmpty())
        assertTrue(parsed.unkeyedKeys.isEmpty())
    }

    private fun assertRejected(
        token: String,
        config: JwtAuthConfig,
        cache: JwksKeyCache?,
        expectedStatus: HttpStatusCode,
    ) {
        val rejected = assertIs<JwtVerificationResult.Rejected>(
            JwtAuth.verify(token, config, cache) { fixedNow },
        )
        assertEquals(expectedStatus, rejected.status)
    }
}
