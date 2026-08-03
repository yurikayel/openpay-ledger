package com.openpay.ledger.di

import io.ktor.client.engine.HttpClientEngine

fun interface KtorEngineProvider {
    fun create(): HttpClientEngine
}

expect fun createKtorEngineProvider(): KtorEngineProvider
