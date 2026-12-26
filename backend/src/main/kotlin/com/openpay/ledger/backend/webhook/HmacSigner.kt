package com.openpay.ledger.backend.webhook

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object HmacSigner {
    const val SIGNATURE_PREFIX = "sha256="
    private const val ALGORITHM = "HmacSHA256"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun sign(payload: String, secret: String): String {
        require(secret.isNotBlank()) { "Webhook signing secret must not be blank" }
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), ALGORITHM))
        val digest = mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
        return SIGNATURE_PREFIX + digest.toLowerHex()
    }

    fun verify(payload: String, secret: String, signatureHeader: String): Boolean {
        if (secret.isBlank() || !signatureHeader.startsWith(SIGNATURE_PREFIX)) {
            return false
        }
        val expected = sign(payload, secret).toByteArray(StandardCharsets.UTF_8)
        val provided = signatureHeader.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expected, provided)
    }

    private fun ByteArray.toLowerHex(): String {
        val result = CharArray(size * 2)
        for (i in indices) {
            val byte = this[i].toInt() and 0xFF
            result[i * 2] = HEX_CHARS[byte ushr 4]
            result[i * 2 + 1] = HEX_CHARS[byte and 0x0F]
        }
        return String(result)
    }
}
