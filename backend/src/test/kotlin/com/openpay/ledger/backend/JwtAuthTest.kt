package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AuditEventsTable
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
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class JwtAuthTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val outbox = OutboxRepository()
    private lateinit var accountId: UUID

    private val jwtConfig = JwtTestFixtures.hs256Config
    private val fixedNow = JwtTestFixtures.FIXED_NOW

    @BeforeTest
    fun setUpDatabase() {
        accountId = JwtTestFixtures.resetDatabase("openpay_jwt_auth")
    }

    @Test
    fun configFromEnvSelectsExpectedModes() {
        assertEquals(AdminAuthMode.FAIL_CLOSED, AdminAuthConfig.fromEnv(emptyMap()).mode)
        assertEquals(
            AdminAuthMode.JWT,
            AdminAuthConfig.fromEnv(mapOf(JwtAuthConfig.ENV_JWT_SECRET to JwtTestFixtures.JWT_SECRET)).mode,
        )
        assertEquals(
            AdminAuthMode.API_KEY_OR_JWT,
            AdminAuthConfig.fromEnv(
                mapOf(
                    AdminAuthConfig.ENV_ADMIN_API_KEY to JwtTestFixtures.ADMIN_KEY,
                    JwtAuthConfig.ENV_JWT_SECRET to JwtTestFixtures.JWT_SECRET,
                ),
            ).mode,
        )
        val parsed = JwtAuthConfig.fromEnv(
            mapOf(
                JwtAuthConfig.ENV_JWT_SECRET to "  ${JwtTestFixtures.JWT_SECRET}  ",
                JwtAuthConfig.ENV_JWT_ISSUER to "  ${JwtTestFixtures.ISSUER}  ",
                JwtAuthConfig.ENV_JWT_AUDIENCE to "  ${JwtTestFixtures.AUDIENCE}  ",
            ),
        )
        assertEquals(JwtTestFixtures.JWT_SECRET, parsed.normalizedSecret)
        assertEquals(JwtTestFixtures.ISSUER, parsed.normalizedIssuer)
        assertEquals(JwtTestFixtures.AUDIENCE, parsed.normalizedAudience)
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
        val token = JwtTestFixtures.signJwt(
            payload = JwtTestFixtures.buildPayloadJson(
                sub = "ops-alice\r\n<script>@openpay",
                scope = "ledger:read ledger:admin",
            ),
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
        val token = JwtTestFixtures.signJwt(
            payload = JwtTestFixtures.buildPayloadJson(
                sub = null,
                scope = "ledger:admin",
                audElement = JsonArray(listOf(JsonPrimitive("other-service"), JsonPrimitive(JwtTestFixtures.AUDIENCE))),
            ),
        )
        val result = JwtAuth.verify(token, jwtConfig) { fixedNow }
        val valid = assertIs<JwtVerificationResult.Valid>(result)
        assertNull(valid.claims.subject)
        assertEquals("admin:jwt", AdminAuth.formatActor(AdminAuth.ACTOR_JWT, valid.claims.subject))
    }

    @Test
    fun algNoneAndWrongAlgorithmsAreRejectedWith401() = testApplication {
        val algNoneToken = JwtTestFixtures.unsignedJwt(alg = "none")
        val rs256Token = JwtTestFixtures.signJwt(alg = "RS256")
        val missingAlgToken = JwtTestFixtures.unsignedJwt(alg = null)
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
            JwtTestFixtures.assertNoSecretLeak(resp.bodyAsText(), badToken)
        }
    }

    @Test
    fun tamperedSignatureOrPayloadIsRejectedWith401() = testApplication {
        val valid = JwtTestFixtures.signJwt()
        val parts = valid.split('.')
        val forgedPayload = JwtTestFixtures.base64Url(
            JwtTestFixtures.buildPayloadJson(sub = "evil", exp = fixedNow + 600).toString(),
        )
        val tamperedPayload = "${parts[0]}.$forgedPayload.${parts[2]}"
        val lastChar = if (parts[2].last() == 'A') 'B' else 'A'
        val tamperedSig = "${parts[0]}.${parts[1]}.${parts[2].dropLast(1)}$lastChar"
        val wrongSecret = JwtTestFixtures.signJwt(secret = "completely-different-hs256-secret!!")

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
            JwtTestFixtures.assertNoSecretLeak(resp.bodyAsText(), badToken)
        }
    }

    @Test
    fun expiredNotYetValidAndMissingExpTokensAreRejectedWith401() = testApplication {
        val expiredAtBoundary = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(exp = fixedNow))
        val expiredPast = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(exp = fixedNow - 1))
        val notYetValid = JwtTestFixtures.signJwt(
            payload = JwtTestFixtures.buildPayloadJsonWithNbf(expAndNbf = (fixedNow + 600) to (fixedNow + 1)),
        )
        val validBoundaryNbf = JwtTestFixtures.signJwt(
            payload = JwtTestFixtures.buildPayloadJsonWithNbf(expAndNbf = (fixedNow + 1) to fixedNow),
        )
        val missingExp = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(exp = null))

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
        val wrongIss = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(iss = "https://evil.issuer.test"))
        val missingIss = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(iss = null))
        val wrongAud = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(audElement = JsonPrimitive("wrong-audience")))
        val missingAud = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(audElement = null))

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
        val readOnly = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(scope = "ledger:read ledger:audit"))
        val noScope = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(scope = null))
        val prefixTrap = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(scope = "ledger:admin-readonly"))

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
            JwtTestFixtures.assertNoSecretLeak(resp.bodyAsText(), token)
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
            header(HttpHeaders.Authorization, "Bearer ${JwtTestFixtures.signJwt()}")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
    }

    @Test
    fun dualModeAcceptsEitherValidApiKeyOrValidJwtAndPreservesExistingApiKeyBehavior() = testApplication {
        val token = JwtTestFixtures.signJwt(payload = JwtTestFixtures.buildPayloadJson(sub = "jwt-ops"))
        application {
            module(
                outboxWorkerConfig = OutboxWorkerConfig(enabled = false),
                outboxRepository = outbox,
                adminAuthConfig = AdminAuthConfig(apiKey = JwtTestFixtures.ADMIN_KEY, jwt = jwtConfig),
                jwtClock = { fixedNow },
            )
        }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/admin/reconcile").status)
        val badScheme = client.get("/api/v1/admin/reconcile") {
            header(HttpHeaders.Authorization, "Basic dXNlcjpwYXNz")
        }
        assertEquals(HttpStatusCode.Unauthorized, badScheme.status)

        val wrongKey = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongKey.status)
        val wrongKeyWithJwt = client.get("/api/v1/admin/reconcile") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, "wrong-key")
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Forbidden, wrongKeyWithJwt.status)

        val apiKeyPatch = client.patch("/api/v1/accounts/$accountId/status") {
            header(AdminAuth.HEADER_ADMIN_API_KEY, JwtTestFixtures.ADMIN_KEY)
            header(AdminAuth.HEADER_ADMIN_ACTOR, "key-ops")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(BlockAccountRequest.serializer(), BlockAccountRequest(blocked = true)))
        }
        assertEquals(HttpStatusCode.NoContent, apiKeyPatch.status)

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
}
