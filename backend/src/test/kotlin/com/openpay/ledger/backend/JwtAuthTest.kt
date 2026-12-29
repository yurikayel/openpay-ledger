package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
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
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JwtAuthTest {
    private val jwtSecret = "super-secret-hs256-signing-key-32bytes!!"
    private val adminKey = "test-api-key-value"
    private val issuer = "https://auth.openpay.test"
    private val audience = "openpay-ledger-admin"
    private val jwksUrl = "https://auth.openpay.test/.well-known/jwks.json"
    private val fixedNow = 1_750_000_000L
    private val json = Json { ignoreUnknownKeys = true }
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val outbox = OutboxRepository()
    private lateinit var accountId: UUID

    private val jwtConfig = JwtAuthConfig(
        secret = jwtSecret,
        issuer = issuer,
        audience = audience,
    )

    private val jwksConfig = JwtAuthConfig(
        jwksUrl = jwksUrl,
        issuer = issuer,
        audience = audience,
    )

    companion object {
        private val rsaKeyPair1: KeyPair = generateRsaKeyPair(2048)
        private val rsaKeyPair2: KeyPair = generateRsaKeyPair(2048)
        private val weakRsaKeyPair: KeyPair = generateRsaKeyPair(1024)

        private fun generateRsaKeyPair(bits: Int): KeyPair =
            KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
    }

    @BeforeTest
    fun setUpDatabase() {
        TestDatabase.connectAndReset(
            "openpay_jwt_auth",
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        transaction {
            accountId = UUID.randomUUID()
            AccountsTable.insert {
                it[id] = accountId
                it[ownerName] = "JWT Test Holder"
                it[email] = "jwt-${UUID.randomUUID()}@example.test"
                it[balance] = 5_000L
                it[currency] = "BRL"
                it[status] = "ACTIVE"
                it[createdAt] = OffsetDateTime.now()
                it[updatedAt] = OffsetDateTime.now()
            }
        }
    }

    @Test
    fun configFromEnvSelectsExpectedModes() {
        assertEquals(AdminAuthMode.FAIL_CLOSED, AdminAuthConfig.fromEnv(emptyMap()).mode)
        assertEquals(
            AdminAuthMode.JWT,
            AdminAuthConfig.fromEnv(mapOf(JwtAuthConfig.ENV_JWT_SECRET to jwtSecret)).mode,
        )
        assertEquals(
            AdminAuthMode.API_KEY_OR_JWT,
            AdminAuthConfig.fromEnv(
                mapOf(
                    AdminAuthConfig.ENV_ADMIN_API_KEY to adminKey,
                    JwtAuthConfig.ENV_JWT_SECRET to jwtSecret,
                ),
            ).mode,
        )
        val parsed = JwtAuthConfig.fromEnv(
            mapOf(
                JwtAuthConfig.ENV_JWT_SECRET to "  $jwtSecret  ",
                JwtAuthConfig.ENV_JWT_ISSUER to "  $issuer  ",
                JwtAuthConfig.ENV_JWT_AUDIENCE to "  $audience  ",
            ),
        )
        assertEquals(jwtSecret, parsed.normalizedSecret)
        assertEquals(issuer, parsed.normalizedIssuer)
        assertEquals(audience, parsed.normalizedAudience)
    }

    @Test
    fun extractBearerTokenHandlesValidAndMalformedSchemes() {
        assertEquals("a.b.c", JwtAuth.extractBearerToken("Bearer a.b.c"))
        assertEquals("a.b.c", JwtAuth.extractBearerToken("bearer a.b.c"))
        assertNull(JwtAuth.extractBearerToken(null))
        assertNull(JwtAuth.extractBearerToken(""))
        assertNull(JwtAuth.extractBearerToken("Basic abc"))
        assertNull(JwtAuth.extractBearerToken("Bearer "))
        assertNull(JwtAuth.extractBearerToken("Bearer a b"))
    }

    @Test
    fun validJwtWithAdminScopePassesAndAttributesSanitizedSubInAuditLog() = testApplication {
        val token = signJwt(
            sub = "ops-alice\r\n<script>@openpay",
            scope = "ledger:read ledger:admin",
        )
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        val reconcile = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, reconcile.status)

        val patchResp = client.patch("/api/v1/accounts/$accountId/status") {
            header(HttpHeaders.Authorization, "Bearer $token")
            // Client-supplied X-Admin-Actor must not override the signed JWT sub claim.
            header(AdminAuth.HEADER_ADMIN_ACTOR, "spoofed-actor")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, patchResp.status)

        val recordedActor = transaction {
            AuditEventsTable.selectAll().single()[AuditEventsTable.actor]
        }
        assertEquals("admin:jwt:ops-alicescript@openpay", recordedActor)
    }

    @Test
    fun validJwtWithArrayAudiencePassesAndMissingSubUsesBaseActor() {
        val token = signJwt(
            sub = null,
            scope = "ledger:admin",
            audElement = JsonArray(listOf(JsonPrimitive("other-service"), JsonPrimitive(audience))),
        )
        val result = JwtAuth.verify(token, jwtConfig) { fixedNow }
        val valid = assertIs<JwtVerificationResult.Valid>(result)
        assertNull(valid.claims.subject)
        assertEquals("admin:jwt", AdminAuth.formatActor(AdminAuth.ACTOR_JWT, valid.claims.subject))
    }

    @Test
    fun algNoneAndWrongAlgorithmsAreRejectedWith401() = testApplication {
        val algNoneToken = unsignedJwt(alg = "none")
        val rs256Token = signJwt(alg = "RS256")
        val missingAlgToken = unsignedJwt(alg = null)
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        for (badToken in listOf(algNoneToken, rs256Token, missingAlgToken)) {
            val resp = client.get("/api/v1/admin/reconcile") {
                header(HttpHeaders.Authorization, "Bearer $badToken")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
            assertNoSecretLeak(resp.bodyAsText(), badToken)
        }
    }

    @Test
    fun tamperedSignatureOrPayloadIsRejectedWith401() = testApplication {
        val valid = signJwt(scope = "ledger:admin")
        val parts = valid.split('.')
        val forgedPayload = base64Url(
            buildPayloadJson(sub = "evil", scope = "ledger:admin", exp = fixedNow + 600).toString(),
        )
        val tamperedPayload = "${parts[0]}.$forgedPayload.${parts[2]}"
        val lastChar = if (parts[2].last() == 'A') 'B' else 'A'
        val tamperedSig = "${parts[0]}.${parts[1]}.${parts[2].dropLast(1)}$lastChar"
        val wrongSecret = signJwt(secret = "completely-different-hs256-secret!!")

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        for (badToken in listOf(tamperedPayload, tamperedSig, wrongSecret, "not-a-jwt", "a.b.c.d")) {
            val resp = client.get("/api/v1/admin/reconcile") {
                header(HttpHeaders.Authorization, "Bearer $badToken")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
            assertNoSecretLeak(resp.bodyAsText(), badToken)
        }
    }

    @Test
    fun expiredNotYetValidAndMissingExpTokensAreRejectedWith401() = testApplication {
        val expiredAtBoundary = signJwt(exp = fixedNow)
        val expiredPast = signJwt(exp = fixedNow - 1)
        val notYetValid = signJwt(exp = fixedNow + 600, nbf = fixedNow + 1)
        val validBoundaryNbf = signJwt(exp = fixedNow + 1, nbf = fixedNow)
        val missingExp = signJwt(exp = null)

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        for (badToken in listOf(expiredAtBoundary, expiredPast, notYetValid, missingExp)) {
            val resp = client.get("/api/v1/admin/reconcile") {
                header(HttpHeaders.Authorization, "Bearer $badToken")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        }

        val okResp = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Bearer $validBoundaryNbf")
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
    }

    @Test
    fun wrongIssuerAndWrongAudienceAreRejectedWith401() = testApplication {
        val wrongIss = signJwt(iss = "https://evil.issuer.test")
        val missingIss = signJwt(iss = null)
        val wrongAud = signJwt(audElement = JsonPrimitive("wrong-audience"))
        val missingAud = signJwt(audElement = null)

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        for (badToken in listOf(wrongIss, missingIss, wrongAud, missingAud)) {
            val resp = client.get("/api/v1/admin/reconcile") {
                header(HttpHeaders.Authorization, "Bearer $badToken")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        }
    }

    @Test
    fun validJwtMissingAdminScopeIsRejectedWith403() = testApplication {
        val readOnly = signJwt(scope = "ledger:read ledger:audit")
        val noScope = signJwt(scope = null)
        val prefixTrap = signJwt(scope = "ledger:admin-readonly")

        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        for (token in listOf(readOnly, noScope, prefixTrap)) {
            val resp = client.get("/api/v1/admin/reconcile") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            assertEquals(HttpStatusCode.Forbidden, resp.status)
            assertNoSecretLeak(resp.bodyAsText(), token)
        }
    }

    @Test
    fun failClosedReturns503WhenNeitherApiKeyNorJwtSecretConfigured() = testApplication {
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(),
                jwtClock = { fixedNow },
            )
        }

        val resp = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Bearer ${signJwt()}")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
    }

    @Test
    fun dualModeAcceptsEitherValidApiKeyOrValidJwtAndPreservesExistingApiKeyBehavior() = testApplication {
        val token = signJwt(sub = "jwt-ops", scope = "ledger:admin")
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(apiKey = adminKey, jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        // Neither credential -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/reconcile").status)

        // Malformed Authorization scheme -> 401
        val badScheme = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Basic dXNlcjpwYXNz")
        }
        assertEquals(HttpStatusCode.Unauthorized, badScheme.status)

        // Invalid X-Admin-Api-Key -> 403 (even if a valid JWT is also sent, fail-closed on bad key)
        val wrongKey = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongKey.status)
        val wrongKeyWithJwt = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongKeyWithJwt.status)

        // Valid X-Admin-Api-Key -> 200 with admin:api-key actor
        val apiKeyPatch = client.patch("/api/v1/accounts/$accountId/status") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, adminKey)
            header(AdminAuth.HEADER_ADMIN_ACTOR, "key-ops")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, apiKeyPatch.status)

        // Valid Bearer JWT -> 200 with admin:jwt actor
        val jwtPatch = client.patch("/api/v1/accounts/$accountId/status") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = false)))
        }
        assertEquals(HttpStatusCode.NoContent, jwtPatch.status)

        val actorsByAction = transaction {
            AuditEventsTable.selectAll().associate {
                it[AuditEventsTable.action] to it[AuditEventsTable.actor]
            }
        }
        assertEquals("admin:api-key:key-ops", actorsByAction["BLOCK"])
        assertEquals("admin:jwt:jwt-ops", actorsByAction["UNBLOCK"])
    }

    @Test
    fun configFromEnvEnablesJwtModeWhenJwksUrlIsConfigured() {
        val parsed = AdminAuthConfig.fromEnv(
            mapOf(
                JwtAuthConfig.ENV_JWT_JWKS_URL to "  $jwksUrl  ",
                JwtAuthConfig.ENV_JWT_ISSUER to issuer,
                JwtAuthConfig.ENV_JWT_AUDIENCE to audience,
            ),
        )
        assertEquals(AdminAuthMode.JWT, parsed.mode)
        assertEquals(jwksUrl, parsed.jwt.normalizedJwksUrl)
        assertNull(parsed.jwt.normalizedSecret)
        assertTrue(parsed.jwt.enabled)
    }

    @Test
    fun rs256JwtWithValidJwksPassesAndAttributesSanitizedSubInAuditLog() = testApplication {
        val fetchCount = AtomicInteger(0)
        val cache = JwksKeyCache(
            fetcher = {
                fetchCount.incrementAndGet()
                buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
            },
            cacheTtlSeconds = 300L,
        )
        val token = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", sub = "oidc-alice\r\n@corp")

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
        var activeJwks = buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
        var now = fixedNow
        val cache = JwksKeyCache(
            fetcher = {
                fetchCount.incrementAndGet()
                activeJwks
            },
            cacheTtlSeconds = 60L,
        )

        val token1 = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", exp = fixedNow + 600)
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token1, jwksConfig, cache) { now })
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token1, jwksConfig, cache) { now + 30 })
        assertEquals(1, fetchCount.get())

        // Rotate to key-2 before TTL expires: unknown kid triggers single refresh
        activeJwks = buildJwksJson("key-2" to (rsaKeyPair2.public as RSAPublicKey))
        val token2 = signRs256Jwt(keyPair = rsaKeyPair2, kid = "key-2", exp = fixedNow + 600)
        assertIs<JwtVerificationResult.Valid>(JwtAuth.verify(token2, jwksConfig, cache) { now + 31 })
        assertEquals(2, fetchCount.get())

        // Unknown kid absent even after refresh triggers exactly one refresh and returns 401
        val unknownToken = signRs256Jwt(keyPair = rsaKeyPair1, kid = "missing-kid", exp = fixedNow + 600)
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
        val jwksJson = buildJwksJson("key-1" to (rsaKeyPair1.public as RSAPublicKey))
        val cache = JwksKeyCache(fetcher = { jwksJson }, cacheTtlSeconds = 300L)

        // Algorithm confusion: HS256 signed with JWKS JSON rejected when only JWKS is configured
        val hs256Attack = signJwt(secret = jwksJson, scope = "ledger:admin")
        val hsRejected = assertIs<JwtVerificationResult.Rejected>(
            JwtAuth.verify(hs256Attack, jwksConfig, cache) { fixedNow },
        )
        assertEquals(HttpStatusCode.Unauthorized, hsRejected.status)

        // Algorithm confusion: RS256 token rejected when only HS256 secret is configured
        val rs256Token = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", scope = "ledger:admin")
        val rsOnHsConfig = assertIs<JwtVerificationResult.Rejected>(
            JwtAuth.verify(rs256Token, jwtConfig, jwksCache = null) { fixedNow },
        )
        assertEquals(HttpStatusCode.Unauthorized, rsOnHsConfig.status)

        // Wrong signing key for claimed kid
        val wrongKeyToken = signRs256Jwt(keyPair = rsaKeyPair2, kid = "key-1", scope = "ledger:admin")
        assertEquals(
            HttpStatusCode.Unauthorized,
            assertIs<JwtVerificationResult.Rejected>(
                JwtAuth.verify(wrongKeyToken, jwksConfig, cache) { fixedNow },
            ).status,
        )

        // alg: none
        assertEquals(
            HttpStatusCode.Unauthorized,
            assertIs<JwtVerificationResult.Rejected>(
                JwtAuth.verify(unsignedJwt(alg = "none"), jwksConfig, cache) { fixedNow },
            ).status,
        )

        // Wrong issuer / audience / expired
        val badIss = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", iss = "https://other.issuer")
        val badAud = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", audElement = JsonPrimitive("other-aud"))
        val expired = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", exp = fixedNow - 1)
        for (token in listOf(badIss, badAud, expired)) {
            assertEquals(
                HttpStatusCode.Unauthorized,
                assertIs<JwtVerificationResult.Rejected>(
                    JwtAuth.verify(token, jwksConfig, cache) { fixedNow },
                ).status,
            )
        }

        // Valid signature but missing ledger:admin scope -> 403
        val lowScope = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1", scope = "ledger:read")
        assertEquals(
            HttpStatusCode.Forbidden,
            assertIs<JwtVerificationResult.Rejected>(
                JwtAuth.verify(lowScope, jwksConfig, cache) { fixedNow },
            ).status,
        )
    }

    @Test
    fun jwksUnavailableReturns503AndWeakOrEncryptionKeysAreIgnored() {
        val failingCache = JwksKeyCache(
            fetcher = { throw JwksFetchException("upstream timeout") },
            cacheTtlSeconds = 60L,
        )
        val token = signRs256Jwt(keyPair = rsaKeyPair1, kid = "key-1")
        val unavailable = assertIs<JwtVerificationResult.Rejected>(
            JwtAuth.verify(token, jwksConfig, failingCache) { fixedNow },
        )
        assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)

        val mixedJwks = buildJsonObject {
            put(
                "keys",
                buildJsonArray {
                    add(rsaJwkObject("enc-key", rsaKeyPair1.public as RSAPublicKey, use = "enc"))
                    add(rsaJwkObject("weak-key", weakRsaKeyPair.public as RSAPublicKey, use = "sig"))
                    add(buildJsonObject { put("kty", JsonPrimitive("EC")); put("kid", JsonPrimitive("ec-key")) })
                },
            )
        }.toString()
        val parsed = JwksKeyCache.parseJwks(mixedJwks, fixedNow, 60L)
        assertTrue(parsed.keysByKid.isEmpty())
        assertTrue(parsed.unkeyedKeys.isEmpty())
    }

    private fun signRs256Jwt(
        keyPair: KeyPair,
        kid: String? = null,
        sub: String? = "oidc-user",
        scope: String? = "ledger:admin",
        iss: String? = issuer,
        audElement: kotlinx.serialization.json.JsonElement? = JsonPrimitive(audience),
        exp: Long? = fixedNow + 300,
        nbf: Long? = null,
    ): String {
        val header = buildJsonObject {
            put("alg", JsonPrimitive(JwtAuth.ALGORITHM_RS256))
            put("typ", JsonPrimitive("JWT"))
            if (kid != null) put("kid", JsonPrimitive(kid))
        }
        val payload = buildPayloadJson(sub, scope, iss, audElement, exp, nbf)
        val signingInput = "${base64Url(header.toString())}.${base64Url(payload.toString())}"
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(signingInput.toByteArray(StandardCharsets.US_ASCII))
        return "$signingInput.${urlEncoder.encodeToString(signer.sign())}"
    }

    private fun buildJwksJson(vararg entries: Pair<String, RSAPublicKey>): String = buildJsonObject {
        put(
            "keys",
            buildJsonArray {
                entries.forEach { (kid, pub) -> add(rsaJwkObject(kid, pub)) }
            },
        )
    }.toString()

    private fun rsaJwkObject(kid: String, publicKey: RSAPublicKey, use: String = "sig"): JsonObject = buildJsonObject {
        put("kty", JsonPrimitive("RSA"))
        put("use", JsonPrimitive(use))
        put("alg", JsonPrimitive(JwtAuth.ALGORITHM_RS256))
        put("kid", JsonPrimitive(kid))
        put("n", JsonPrimitive(encodeUnsignedBigInteger(publicKey.modulus)))
        put("e", JsonPrimitive(encodeUnsignedBigInteger(publicKey.publicExponent)))
    }

    private fun encodeUnsignedBigInteger(value: BigInteger): String {
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        return urlEncoder.encodeToString(unsigned)
    }

    private fun signJwt(
        alg: String = JwtAuth.ALGORITHM_HS256,
        secret: String = jwtSecret,
        sub: String? = "ops-user",
        scope: String? = "ledger:admin",
        iss: String? = issuer,
        audElement: kotlinx.serialization.json.JsonElement? = JsonPrimitive(audience),
        exp: Long? = fixedNow + 300,
        nbf: Long? = null,
    ): String {
        val header = buildJsonObject {
            put("alg", JsonPrimitive(alg))
            put("typ", JsonPrimitive("JWT"))
        }
        val payload = buildPayloadJson(sub, scope, iss, audElement, exp, nbf)
        val signingInput = "${base64Url(header.toString())}.${base64Url(payload.toString())}"
        val signature = urlEncoder.encodeToString(JwtAuth.computeHmacSha256(signingInput, secret))
        return "$signingInput.$signature"
    }

    private fun unsignedJwt(alg: String?): String {
        val header = buildJsonObject {
            if (alg != null) put("alg", JsonPrimitive(alg))
            put("typ", JsonPrimitive("JWT"))
        }
        val payload = buildPayloadJson(sub = "ops-user", scope = "ledger:admin", exp = fixedNow + 300)
        return "${base64Url(header.toString())}.${base64Url(payload.toString())}."
    }

    private fun buildPayloadJson(
        sub: String? = "ops-user",
        scope: String? = "ledger:admin",
        iss: String? = issuer,
        audElement: kotlinx.serialization.json.JsonElement? = JsonPrimitive(audience),
        exp: Long? = fixedNow + 300,
        nbf: Long? = null,
    ): JsonObject = buildJsonObject {
        if (sub != null) put("sub", JsonPrimitive(sub))
        if (scope != null) put("scope", JsonPrimitive(scope))
        if (iss != null) put("iss", JsonPrimitive(iss))
        if (audElement != null) put("aud", audElement)
        if (exp != null) put("exp", JsonPrimitive(exp))
        if (nbf != null) put("nbf", JsonPrimitive(nbf))
    }

    private fun base64Url(value: String): String =
        urlEncoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun assertNoSecretLeak(body: String, token: String) {
        assertFalse(body.contains(jwtSecret), "Response must never leak JWT secret")
        assertFalse(body.contains(token), "Response must never leak raw bearer token")
        assertTrue(body.contains("error"), "Expected structured ApiError JSON")
    }
}
