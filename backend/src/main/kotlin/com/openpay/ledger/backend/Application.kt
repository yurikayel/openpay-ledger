package com.openpay.ledger.backend

import com.openpay.ledger.backend.db.DatabaseFactory
import com.openpay.ledger.backend.repo.IdempotencyConflictException
import com.openpay.ledger.backend.routes.configureAccountRoutes
import com.openpay.ledger.backend.routes.configureHealthRoutes
import com.openpay.ledger.backend.routes.configurePaymentRoutes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ApiError(val error: String)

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
        listOf(4200, 8080, 8081, 8082, 3000, 5173).forEach { port ->
            allowHost("localhost:$port", schemes = listOf("http"))
            allowHost("127.0.0.1:$port", schemes = listOf("http"))
        }
        allowHeader(HttpHeaders.ContentType)
        allowHeader("Idempotency-Key")
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Options)
    }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ApiError(cause.message ?: "Bad request"))
        }
        exception<IdempotencyConflictException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ApiError(cause.message ?: "Idempotency key conflict"))
        }
        exception<Throwable> { call, _ ->
            call.respond(HttpStatusCode.InternalServerError, ApiError("Internal server error"))
        }
    }
    routing {
        configureHealthRoutes()
        configureAccountRoutes()
        configurePaymentRoutes()
    }
}
