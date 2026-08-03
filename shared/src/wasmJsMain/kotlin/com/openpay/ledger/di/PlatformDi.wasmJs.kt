package com.openpay.ledger.di

import io.ktor.client.engine.js.Js

actual fun createKtorEngineProvider(): KtorEngineProvider =
    KtorEngineProvider { Js.create() }

actual fun createAppComponent(): SharedAppComponent = SharedAppComponent::class.create()
