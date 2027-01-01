package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.AccountsTable
import com.openpay.ledger.backend.db.AuditEventsTable
import com.openpay.ledger.backend.db.JournalEntriesTable
import com.openpay.ledger.backend.db.LedgerLinesTable
import com.openpay.ledger.backend.db.OutboxEventsTable
import com.openpay.ledger.backend.db.TransactionsTable
import com.openpay.ledger.backend.security.JwtAuth
import com.openpay.ledger.backend.security.JwtAuthConfig
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.insert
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal object JwtTestFixtures {
    const val JWT_SECRET = "super-secret-hs256-signing-key-32bytes!!"
    const val ADMIN_KEY = "test-api-key-value"
    const val ISSUER = "https://auth.openpay.test"
    const val AUDIENCE = "openpay-ledger-admin"
    const val JWKS_URL = "https://auth.openpay.test/.well-known/jwks.json"
    const val FIXED_NOW = 1_750_000_000L

    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

    val hs256Config = JwtAuthConfig(secret = JWT_SECRET, issuer = ISSUER, audience = AUDIENCE)
    val jwksConfig = JwtAuthConfig(jwksUrl = JWKS_URL, issuer = ISSUER, audience = AUDIENCE)

    val rsaKeyPair1: KeyPair = generateRsaKeyPair(2048)
    val rsaKeyPair2: KeyPair = generateRsaKeyPair(2048)
    val weakRsaKeyPair: KeyPair = generateRsaKeyPair(1024)

    private fun generateRsaKeyPair(bits: Int): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()

    fun resetDatabase(dbName: String): UUID {
        TestDatabase.connectAndReset(
            dbName,
            AccountsTable,
            TransactionsTable,
            AuditEventsTable,
            OutboxEventsTable,
            JournalEntriesTable,
            LedgerLinesTable,
        )
        val accountId = UUID.randomUUID()
        transaction {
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
        return accountId
    }

    fun signJwt(
        alg: String = JwtAuth.ALGORITHM_HS256,
        secret: String = JWT_SECRET,
        payload: JsonObject = buildPayloadJson(),
    ): String {
        val header = buildJsonObject {
            put("alg", JsonPrimitive(alg))
            put("typ", JsonPrimitive("JWT"))
        }
        val signingInput = "${base64Url(header.toString())}.${base64Url(payload.toString())}"
        val signature = urlEncoder.encodeToString(JwtAuth.computeHmacSha256(signingInput, secret))
        return "$signingInput.$signature"
    }

    fun signRs256Jwt(
        keyPair: KeyPair,
        kid: String? = null,
        payload: JsonObject = buildPayloadJson(sub = "oidc-user"),
    ): String {
        val header = buildJsonObject {
            put("alg", JsonPrimitive(JwtAuth.ALGORITHM_RS256))
            put("typ", JsonPrimitive("JWT"))
            if (kid != null) put("kid", JsonPrimitive(kid))
        }
        val signingInput = "${base64Url(header.toString())}.${base64Url(payload.toString())}"
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(signingInput.toByteArray(StandardCharsets.US_ASCII))
        return "$signingInput.${urlEncoder.encodeToString(signer.sign())}"
    }

    fun unsignedJwt(alg: String?): String {
        val header = buildJsonObject {
            if (alg != null) put("alg", JsonPrimitive(alg))
            put("typ", JsonPrimitive("JWT"))
        }
        val payload = buildPayloadJson()
        return "${base64Url(header.toString())}.${base64Url(payload.toString())}."
    }

    fun buildPayloadJson(
        sub: String? = "ops-user",
        scope: String? = "ledger:admin",
        iss: String? = ISSUER,
        audElement: JsonElement? = JsonPrimitive(AUDIENCE),
        exp: Long? = FIXED_NOW + 300,
    ): JsonObject = buildPayloadJsonWithNbf(sub, scope, iss, audElement, exp to null)

    fun buildPayloadJsonWithNbf(
        sub: String? = "ops-user",
        scope: String? = "ledger:admin",
        iss: String? = ISSUER,
        audElement: JsonElement? = JsonPrimitive(AUDIENCE),
        expAndNbf: Pair<Long?, Long?> = (FIXED_NOW + 300) to null,
    ): JsonObject = buildJsonObject {
        val (exp, nbf) = expAndNbf
        if (sub != null) put("sub", JsonPrimitive(sub))
        if (scope != null) put("scope", JsonPrimitive(scope))
        if (iss != null) put("iss", JsonPrimitive(iss))
        if (audElement != null) put("aud", audElement)
        if (exp != null) put("exp", JsonPrimitive(exp))
        if (nbf != null) put("nbf", JsonPrimitive(nbf))
    }

    fun buildJwksJson(vararg entries: Pair<String, RSAPublicKey>): String = buildJsonObject {
        put(
            "keys",
            buildJsonArray {
                entries.forEach { (kid, pub) -> add(rsaJwkObject(kid, pub)) }
            },
        )
    }.toString()

    fun rsaJwkObject(kid: String, publicKey: RSAPublicKey, use: String = "sig"): JsonObject = buildJsonObject {
        put("kty", JsonPrimitive("RSA"))
        put("use", JsonPrimitive(use))
        put("alg", JsonPrimitive(JwtAuth.ALGORITHM_RS256))
        put("kid", JsonPrimitive(kid))
        put("n", JsonPrimitive(encodeUnsignedBigInteger(publicKey.modulus)))
        put("e", JsonPrimitive(encodeUnsignedBigInteger(publicKey.publicExponent)))
    }

    fun base64Url(value: String): String =
        urlEncoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    fun assertNoSecretLeak(body: String, token: String) {
        assertFalse(body.contains(JWT_SECRET), "Response must never leak JWT secret")
        assertFalse(body.contains(token), "Response must never leak raw bearer token")
        assertTrue(body.contains("error"), "Expected structured ApiError JSON")
    }

    private fun encodeUnsignedBigInteger(value: BigInteger): String {
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        return urlEncoder.encodeToString(unsigned)
    }
}
