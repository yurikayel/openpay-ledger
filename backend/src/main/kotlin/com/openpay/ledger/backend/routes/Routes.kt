package com.openpay.ledger.backend.routes

import com.openpay.ledger.backend.ApiError
import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.model.HealthResponseDto
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.AuditRepository
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.ReplayOutcome
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.security.authorizeAdmin
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

private val accounts = AccountRepository()
private val statements = StatementRepository()
private val ledger = LedgerRepository()
private val defaultPayments = PaymentRepository(ledger = ledger)
private val audit = AuditRepository()
private val PROMETHEUS_CONTENT_TYPE = ContentType.parse("text/plain; version=0.0.4; charset=utf-8")

fun checkDatabaseConnection(): Boolean = try {
    transaction {
        exec("SELECT 1") { rs -> rs.next() } ?: false
    }
} catch (_: Throwable) {
    false
}

fun Route.configureHealthRoutes(dbHealthCheck: () -> Boolean = ::checkDatabaseConnection) {
    get("/health") {
        val dbUp = dbHealthCheck()
        if (dbUp) {
            call.respond(HttpStatusCode.OK, HealthResponseDto(status = "ok", database = "up"))
        } else {
            call.respond(HttpStatusCode.ServiceUnavailable, HealthResponseDto(status = "degraded", database = "down"))
        }
    }
}

fun Route.configureAccountRoutes(adminAuthConfig: AdminAuthConfig = AdminAuthConfig()) {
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
    get("/api/v1/accounts/{id}/journal") {
        val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val journal = ledger.getAccountJournal(UUID.fromString(id))
            ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "Account not found"))
        call.respond(journal)
    }
    patch("/api/v1/accounts/{id}/status") {
        val actor = call.authorizeAdmin(adminAuthConfig) ?: return@patch
        val id = call.parameters["id"] ?: return@patch call.respond(HttpStatusCode.BadRequest)
        val body = call.receive<BlockAccountRequest>()
        val updated = accounts.setBlocked(UUID.fromString(id), body.blocked, actor = actor)
        if (!updated) return@patch call.respond(HttpStatusCode.NotFound, mapOf("error" to "Account not found"))
        call.respond(HttpStatusCode.NoContent)
    }
    get("/api/v1/audit") {
        call.respond(audit.list())
    }
}

fun Route.configureMetricsRoutes(metrics: LedgerMetrics) {
    get("/metrics") {
        call.respondText(metrics.scrape(), contentType = PROMETHEUS_CONTENT_TYPE)
    }
}

fun Route.configurePaymentRoutes(payments: PaymentRepository = defaultPayments) {
    post("/api/v1/payments") {
        val request = call.receive<PaymentRequestDto>()
        val key = call.request.headers["Idempotency-Key"]
        call.respond(payments.pay(request, key, requestId = call.callId))
    }
}

fun Route.configureAdminRoutes(
    ledger: LedgerRepository,
    outbox: OutboxRepository,
    metrics: LedgerMetrics,
    adminAuthConfig: AdminAuthConfig = AdminAuthConfig(),
) {
    get("/api/v1/admin/reconcile") {
        call.authorizeAdmin(adminAuthConfig) ?: return@get
        call.respond(HttpStatusCode.OK, ledger.reconcile())
    }
    post("/api/v1/admin/outbox/{id}/replay") {
        val actor = call.authorizeAdmin(adminAuthConfig) ?: return@post
        val id = call.parameters["id"]
            ?: return@post call.respond(HttpStatusCode.BadRequest, ApiError("Missing outbox event id"))
        when (val result = outbox.replayDeadLetter(UUID.fromString(id), actor = actor)) {
            is ReplayOutcome.Replayed -> {
                metrics.recordOutboxReplay()
                call.respond(HttpStatusCode.OK, result.event)
            }
            ReplayOutcome.NotFound ->
                call.respond(HttpStatusCode.NotFound, ApiError("Outbox event not found"))
            is ReplayOutcome.NotDeadLetter ->
                call.respond(
                    HttpStatusCode.Conflict,
                    ApiError("Outbox event is ${result.currentStatus}; only DEAD_LETTER events can be replayed"),
                )
        }
    }
}
