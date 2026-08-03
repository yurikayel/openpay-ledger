package com.openpay.ledger.di

import io.ktor.client.engine.cio.CIO

actual fun createKtorEngineProvider(): KtorEngineProvider =
    KtorEngineProvider { CIO.create() }

actual fun createAppComponent(): SharedAppComponent = SharedAppComponent::class.create()
