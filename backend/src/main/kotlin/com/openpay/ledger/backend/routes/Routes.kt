package com.openpay.ledger.backend.routes

import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.AuditRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.StatementRepository
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import java.util.UUID

private val accounts = AccountRepository()
private val statements = StatementRepository()
private val payments = PaymentRepository()
private val audit = AuditRepository()

fun Route.configureHealthRoutes() {
    get("/health") {
        call.respond(mapOf("status" to "ok"))
    }
}

fun Route.configureAccountRoutes() {
    get("/api/v1/accounts") {
        call.respond(accounts.list())
    }
    get("/api/v1/accounts/{id}") {
        val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val account = accounts.get(UUID.fromString(id))
            ?: return@get call.respond(HttpStatusCode.NotFound)
        call.respond(account)
    }
    get("/api/v1/accounts/{id}/statement") {
        val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        call.respond(statements.list(UUID.fromString(id)))
    }
    patch("/api/v1/accounts/{id}/status") {
        val id = call.parameters["id"] ?: return@patch call.respond(HttpStatusCode.BadRequest)
        val body = call.receive<BlockAccountRequest>()
        val updated = accounts.setBlocked(UUID.fromString(id), body.blocked, actor = "admin")
        if (!updated) return@patch call.respond(HttpStatusCode.NotFound, mapOf("error" to "Account not found"))
        call.respond(HttpStatusCode.NoContent)
    }
    get("/api/v1/audit") {
        call.respond(audit.list())
    }
}

fun Route.configurePaymentRoutes() {
    post("/api/v1/payments") {
        val request = call.receive<PaymentRequestDto>()
        val key = call.request.headers["Idempotency-Key"]
        call.respond(payments.pay(request, key))
    }
}
