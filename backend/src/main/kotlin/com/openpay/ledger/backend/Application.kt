package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.DatabaseFactory
import com.openpay.ledger.backend.routes.configureAccountRoutes
import com.openpay.ledger.backend.routes.configureHealthRoutes
import com.openpay.ledger.backend.routes.configurePaymentRoutes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json

fun main() {
    DatabaseFactory.init()
    embeddedServer(Netty, port = 8080, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

fun Application.module() {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; isLenient = true })
    }
    install(CORS) {
        allowHost("localhost:4200", schemes = listOf("http"))
        allowHost("127.0.0.1:4200", schemes = listOf("http"))
        allowHeader(HttpHeaders.ContentType)
        allowHeader("Idempotency-Key")
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
    }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respondText(cause.message ?: "Bad request", status = io.ktor.http.HttpStatusCode.BadRequest)
        }
        exception<Throwable> { call, cause ->
            call.respondText(cause.message ?: "Error", status = io.ktor.http.HttpStatusCode.InternalServerError)
        }
    }
    routing {
        configureHealthRoutes()
        configureAccountRoutes()
        configurePaymentRoutes()
    }
}
