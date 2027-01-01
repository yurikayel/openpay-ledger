package com.openpay.ledger.backend.routes

import com.openpay.ledger.backend.ApiError
import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.model.HealthResponseDto
import com.openpay.ledger.backend.model.LivenessResponseDto
import com.openpay.ledger.backend.model.OutboxEventListDto
import com.openpay.ledger.backend.model.PaymentRequestDto
import com.openpay.ledger.backend.model.RefundRequestDto
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.RefundOutcomeMetric
import com.openpay.ledger.backend.repo.AccountRepository
import com.openpay.ledger.backend.repo.AuditRepository
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundOutcome
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.repo.ReplayOutcome
import com.openpay.ledger.backend.repo.StatementRepository
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.security.JwksKeyCache
import com.openpay.ledger.backend.security.JwtAuth
import com.openpay.ledger.backend.security.authorizeAdmin
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

private val accounts = AccountRepository()
private val statements = StatementRepository()
private val ledger = LedgerRepository()
private val defaultPayments = PaymentRepository(ledger = ledger)
private val defaultRefunds = RefundRepository(ledger = ledger)
private val audit = AuditRepository()
private val PROMETHEUS_CONTENT_TYPE = ContentType.parse("text/plain; version=0.0.4; charset=utf-8")
private val refundJson = Json { ignoreUnknownKeys = true; isLenient = true }

fun checkDatabaseConnection(): Boolean = try {
    transaction { exec("SELECT 1") { rs -> rs.next() } ?: false }
} catch (_: Throwable) {
    false
}

fun Route.configureHealthRoutes(dbHealthCheck: () -> Boolean = ::checkDatabaseConnection) {
    get("/health") { respondReadiness(call, dbHealthCheck) }
    get("/health/live") { call.respond(HttpStatusCode.OK, LivenessResponseDto(status = "ok")) }
    get("/health/ready") { respondReadiness(call, dbHealthCheck) }
}

private suspend fun respondReadiness(call: ApplicationCall, dbHealthCheck: () -> Boolean) {
    if (dbHealthCheck()) {
        call.respond(HttpStatusCode.OK, HealthResponseDto(status = "ok", database = "up"))
    } else {
        call.respond(HttpStatusCode.ServiceUnavailable, HealthResponseDto(status = "degraded", database = "down"))
    }
}

fun Route.configureAccountRoutes(
    adminAuthConfig: AdminAuthConfig = AdminAuthConfig(),
    jwtClock: () -> Long = JwtAuth::defaultClock,
    jwksCache: JwksKeyCache? = null,
) {
    get("/api/v1/accounts") { call.respond(accounts.list()) }
    get("/api/v1/accounts/{id}") { handleGetAccount(call) }
    get("/api/v1/accounts/{id}/statement") { handleGetStatement(call) }
    get("/api/v1/accounts/{id}/journal") { handleGetJournal(call) }
    patch("/api/v1/accounts/{id}/status") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@patch
        handleSetAccountStatus(call, actor)
    }
    get("/api/v1/audit") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        handleListAudit(call)
    }
}

private suspend fun handleGetAccount(call: ApplicationCall) {
    val id = call.parameters["id"] ?: return call.respond(HttpStatusCode.BadRequest)
    val account = accounts.get(UUID.fromString(id)) ?: return call.respond(HttpStatusCode.NotFound)
    call.respond(account)
}

private suspend fun handleGetStatement(call: ApplicationCall) {
    val accountId = parseUuidOrNull(call.parameters["id"])
        ?: return call.respond(HttpStatusCode.BadRequest, ApiError("Invalid account id"))
    val limit = parseLimitParam(
        values = call.request.queryParameters.getAll("limit"),
        defaultLimit = StatementRepository.DEFAULT_LIST_LIMIT,
        maxLimit = StatementRepository.MAX_LIST_LIMIT,
    )
    val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
    val items = statements.list(accountId, limit = limit, offset = offset)
        ?: return call.respond(HttpStatusCode.NotFound, ApiError("Account not found"))
    call.respond(HttpStatusCode.OK, items)
}

private suspend fun handleGetJournal(call: ApplicationCall) {
    val accountId = parseUuidOrNull(call.parameters["id"])
        ?: return call.respond(HttpStatusCode.BadRequest, ApiError("Invalid account id"))
    val limit = parseLimitParam(
        values = call.request.queryParameters.getAll("limit"),
        defaultLimit = LedgerRepository.DEFAULT_LIST_LIMIT,
        maxLimit = LedgerRepository.MAX_LIST_LIMIT,
    )
    val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
    val journal = ledger.getAccountJournal(accountId, limit = limit, offset = offset)
        ?: return call.respond(HttpStatusCode.NotFound, ApiError("Account not found"))
    call.respond(HttpStatusCode.OK, journal)
}

private suspend fun handleSetAccountStatus(call: ApplicationCall, actor: String) {
    val id = call.parameters["id"] ?: return call.respond(HttpStatusCode.BadRequest)
    val body = call.receive<BlockAccountRequest>()
    val updated = accounts.setBlocked(UUID.fromString(id), body.blocked, actor = actor)
    if (!updated) return call.respond(HttpStatusCode.NotFound, mapOf("error" to "Account not found"))
    call.respond(HttpStatusCode.NoContent)
}

private suspend fun handleListAudit(call: ApplicationCall) {
    val limit = parseLimitParam(
        values = call.request.queryParameters.getAll("limit"),
        defaultLimit = AuditRepository.DEFAULT_LIST_LIMIT,
        maxLimit = AuditRepository.MAX_LIST_LIMIT,
    )
    val actor = parseAuditFilterParam("actor", call.request.queryParameters.getAll("actor"), AUDIT_ACTOR_FILTER_PATTERN)
    val action = parseAuditFilterParam("action", call.request.queryParameters.getAll("action"), AUDIT_ACTION_FILTER_PATTERN)
    call.respond(HttpStatusCode.OK, audit.list(limit = limit, actor = actor, action = action))
}

fun Route.configureMetricsRoutes(metrics: LedgerMetrics) {
    get("/metrics") {
        call.respondText(metrics.scrape(), contentType = PROMETHEUS_CONTENT_TYPE)
    }
}

fun Route.configureBffRoutes(bff: AccountOverviewBff) {
    get("/api/v1/bff/accounts/{id}/overview") {
        val accountId = parseUuidOrNull(call.parameters["id"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("Invalid account id"))
        val limit = parseLimitParam(
            values = call.request.queryParameters.getAll("limit"),
            defaultLimit = AccountOverviewBff.DEFAULT_LIMIT,
            maxLimit = AccountOverviewBff.MAX_LIMIT,
        )
        val result = bff.getOverview(accountId, limit = limit)
            ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("Account not found"))
        call.response.headers.append("X-Cache", result.cacheOutcome.name)
        val maxAgeSeconds = (bff.cacheTtlMs / 1000L).coerceAtLeast(0L)
        call.response.headers.append(
            HttpHeaders.CacheControl,
            if (result.overview.partial) "no-store" else "private, max-age=$maxAgeSeconds",
        )
        call.respond(HttpStatusCode.OK, result.overview)
    }
}

fun Route.configurePaymentRoutes(
    payments: PaymentRepository = defaultPayments,
    refunds: RefundRepository = defaultRefunds,
    metrics: LedgerMetrics? = null,
    adminAuthConfig: AdminAuthConfig = AdminAuthConfig(),
    jwtClock: () -> Long = JwtAuth::defaultClock,
    jwksCache: JwksKeyCache? = null,
) {
    post("/api/v1/payments") {
        val request = call.receive<PaymentRequestDto>()
        call.respond(payments.pay(request, call.request.headers["Idempotency-Key"], requestId = call.callId))
    }
    get("/api/v1/payments/{id}") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        handleLookupPayment(call, payments)
    }
    post("/api/v1/payments/{id}/refund") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@post
        handleRefundPayment(call, refunds, metrics, actor)
    }
}

private suspend fun handleLookupPayment(call: ApplicationCall, payments: PaymentRepository) {
    val paymentId = parseUuidOrNull(call.parameters["id"])
        ?: return call.respond(HttpStatusCode.BadRequest, ApiError("Invalid payment id"))
    val summary = payments.findSummary(paymentId)
        ?: return call.respond(HttpStatusCode.NotFound, ApiError("Payment not found"))
    call.respond(HttpStatusCode.OK, summary)
}

private suspend fun handleRefundPayment(
    call: ApplicationCall,
    refunds: RefundRepository,
    metrics: LedgerMetrics?,
    actor: String,
) {
    val paymentId = parsePaymentUuid(call.parameters["id"], metrics)
        ?: return call.respond(HttpStatusCode.BadRequest, ApiError("Invalid payment id"))
    val parsedBody = receiveRefundBodyOrRespondError(call, metrics) ?: return
    val headerKey = call.request.headers["Idempotency-Key"]
    respondRefundOutcome(
        call,
        refunds.refund(paymentId, headerKey, parsedBody.request, actor = actor, requestId = call.callId),
    )
}

private data class ParsedRefundBody(val request: RefundRequestDto?)

private suspend fun receiveRefundBodyOrRespondError(
    call: ApplicationCall,
    metrics: LedgerMetrics?,
): ParsedRefundBody? = try {
    val raw = call.receiveText()
    if (raw.isBlank()) {
        ParsedRefundBody(null)
    } else {
        ParsedRefundBody(refundJson.decodeFromString(RefundRequestDto.serializer(), raw))
    }
} catch (_: SerializationException) {
    metrics?.recordRefundOutcome(RefundOutcomeMetric.INVALID)
    call.respond(HttpStatusCode.BadRequest, ApiError("Invalid refund request body"))
    null
} catch (_: IllegalArgumentException) {
    metrics?.recordRefundOutcome(RefundOutcomeMetric.INVALID)
    call.respond(HttpStatusCode.BadRequest, ApiError("Invalid refund request body"))
    null
}

private suspend fun respondRefundOutcome(call: ApplicationCall, outcome: RefundOutcome) {
    when (outcome) {
        is RefundOutcome.Refunded -> call.respond(HttpStatusCode.OK, outcome.result)
        RefundOutcome.NotFound -> call.respond(HttpStatusCode.NotFound, ApiError("Payment not found"))
        is RefundOutcome.Conflict -> call.respond(HttpStatusCode.Conflict, ApiError(outcome.message))
        is RefundOutcome.Invalid -> call.respond(HttpStatusCode.BadRequest, ApiError(outcome.message))
    }
}

fun Route.configureAdminRoutes(
    ledger: LedgerRepository,
    outbox: OutboxRepository,
    metrics: LedgerMetrics,
    adminAuthConfig: AdminAuthConfig = AdminAuthConfig(),
    jwtClock: () -> Long = JwtAuth::defaultClock,
    jwksCache: JwksKeyCache? = null,
) {
    get("/api/v1/admin/reconcile") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        call.respond(HttpStatusCode.OK, ledger.reconcile())
    }
    get("/api/v1/admin/outbox") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        handleListOutbox(call, outbox)
    }
    post("/api/v1/admin/outbox/{id}/replay") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@post
        handleReplayOutbox(call, outbox, metrics, actor)
    }
}

private suspend fun handleListOutbox(call: ApplicationCall, outbox: OutboxRepository) {
    val statusFilter = parseOutboxStatusParam(call.request.queryParameters.getAll("status"))
    val limit = parseLimitParam(
        values = call.request.queryParameters.getAll("limit"),
        defaultLimit = OutboxRepository.DEFAULT_LIST_LIMIT,
        maxLimit = OutboxRepository.MAX_LIST_LIMIT,
    )
    val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
    val events = outbox.listSummaries(status = statusFilter, limit = limit, offset = offset)
    call.respond(HttpStatusCode.OK, OutboxEventListDto(events = events, statusFilter = statusFilter, limit = limit))
}

private suspend fun handleReplayOutbox(
    call: ApplicationCall,
    outbox: OutboxRepository,
    metrics: LedgerMetrics,
    actor: String,
) {
    val id = call.parameters["id"]
        ?: return call.respond(HttpStatusCode.BadRequest, ApiError("Missing outbox event id"))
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
