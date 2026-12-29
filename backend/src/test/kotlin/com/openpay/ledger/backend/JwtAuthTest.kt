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
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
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
