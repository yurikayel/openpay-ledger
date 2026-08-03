package com.openpay.ledger.backend

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ApiErrorTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun apiErrorSerializesToJsonObject() {
        val encoded = json.encodeToString(ApiError.serializer(), ApiError("Account blocked"))
        assertEquals("""{"error":"Account blocked"}""", encoded)
    }
}
