package com.openpay.ledger.di

import com.openpay.ledger.data.AccountRepositoryImpl
import com.openpay.ledger.data.PaymentRepositoryImpl
import com.openpay.ledger.data.StatementRepositoryImpl
import com.openpay.ledger.data.local.LocalStore
import com.openpay.ledger.data.local.createLocalStore
import com.openpay.ledger.data.remote.OpenPayApi
import com.openpay.ledger.domain.repository.AccountRepository
import com.openpay.ledger.domain.repository.PaymentRepository
import com.openpay.ledger.domain.repository.StatementRepository
import com.openpay.ledger.presentation.HomeViewModel
import io.ktor.client.HttpClient
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import me.tatarka.inject.annotations.Component
import me.tatarka.inject.annotations.Provides

@Component
@AppScope
abstract class SharedAppComponent {
    abstract val homeViewModel: HomeViewModel

    @Provides
    @AppScope
    fun provideJson(): Json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Provides
    @AppScope
    fun provideKtorEngineProvider(): KtorEngineProvider = createKtorEngineProvider()

    @Provides
    @AppScope
    fun provideHttpClient(json: Json, engine: KtorEngineProvider): HttpClient =
        HttpClient(engine.create()) {
            install(ContentNegotiation) { json(json) }
            install(Logging) {
                logger = object : Logger {
                    override fun log(message: String) = println(message)
                }
                level = LogLevel.INFO
            }
        }

    @Provides
    @AppScope
    fun provideLocalStore(): LocalStore = createLocalStore()

    @Provides
    @AppScope
    fun provideAccountRepository(impl: AccountRepositoryImpl): AccountRepository = impl

    @Provides
    @AppScope
    fun provideStatementRepository(impl: StatementRepositoryImpl): StatementRepository = impl

    @Provides
    @AppScope
    fun providePaymentRepository(impl: PaymentRepositoryImpl): PaymentRepository = impl

    companion object
}

expect fun createAppComponent(): SharedAppComponent
