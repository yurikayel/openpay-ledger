package com.openpay.ledger.backend

import com.openpay.ledger.backend.webhook.HmacSigner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HmacSignerTest {
    @Test
    fun signProducesSha256PrefixedLowercaseHex() {
        // Known HMAC-SHA256 vector for key="secret" and message="hello"
        val signature = HmacSigner.sign(payload = "hello", secret = "secret")
        assertEquals(
            "sha256=88aab3ede8d3adf94d26ab90d3bafd4a2083070c3bcce9c014ee04a443847c0b",
            signature,
        )
    }

    @Test
    fun verifyAcceptsValidSignature() {
        val payload = """{"event":"payment.completed","amountCents":1500}"""
        val secret = "whsec_test_key"
        val signature = HmacSigner.sign(payload, secret)
        assertTrue(HmacSigner.verify(payload, secret, signature))
    }

    @Test
    fun verifyRejectsTamperedPayload() {
        val secret = "whsec_test_key"
        val signature = HmacSigner.sign("""{"amountCents":1500}""", secret)
        assertFalse(HmacSigner.verify("""{"amountCents":9999}""", secret, signature))
    }

    @Test
    fun verifyRejectsWrongSecretOrMalformedHeader() {
        val payload = """{"amountCents":1500}"""
        val signature = HmacSigner.sign(payload, "correct-secret")
        assertFalse(HmacSigner.verify(payload, "wrong-secret", signature))
        assertFalse(HmacSigner.verify(payload, "correct-secret", signature.removePrefix("sha256=")))
        assertFalse(HmacSigner.verify(payload, " ", signature))
    }
}
