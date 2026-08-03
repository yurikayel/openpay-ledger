package com.openpay.ledger.di

import io.ktor.client.engine.okhttp.OkHttp

actual fun createKtorEngineProvider(): KtorEngineProvider =
    KtorEngineProvider { OkHttp.create() }

actual fun createAppComponent(): SharedAppComponent = SharedAppComponent::class.create()
