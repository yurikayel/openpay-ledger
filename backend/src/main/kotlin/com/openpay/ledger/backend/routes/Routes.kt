package com.openpay.ledger.backend.routes

import com.openpay.ledger.backend.ApiError
import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.model.BlockAccountRequest
import com.openpay.ledger.backend.model.HealthResponseDto
import com.openpay.ledger.backend.model.LivenessResponseDto
import com.openpay.ledger.backend.model.OutboxEventListDto
import com.openpay.ledger.backend.model.OutboxEventStatus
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

fun checkDatabaseConnection(): Boolean = try {
    transaction {
        exec("SELECT 1") { rs -> rs.next() } ?: false
    }
} catch (_: Throwable) {
    false
}

fun Route.configureHealthRoutes(dbHealthCheck: () -> Boolean = ::checkDatabaseConnection) {
    get("/health") {
        respondReadiness(call, dbHealthCheck)
    }
    get("/health/live") {
        call.respond(HttpStatusCode.OK, LivenessResponseDto(status = "ok"))
    }
    get("/health/ready") {
        respondReadiness(call, dbHealthCheck)
    }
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
        val accountId = parseUuidOrNull(call.parameters["id"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("Invalid account id"))
        val limit = parseLimitParam(
            values = call.request.queryParameters.getAll("limit"),
            defaultLimit = StatementRepository.DEFAULT_LIST_LIMIT,
            maxLimit = StatementRepository.MAX_LIST_LIMIT,
        )
        val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
        val items = statements.list(accountId, limit = limit, offset = offset)
            ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("Account not found"))
        call.respond(HttpStatusCode.OK, items)
    }
    get("/api/v1/accounts/{id}/journal") {
        val accountId = parseUuidOrNull(call.parameters["id"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("Invalid account id"))
        val limit = parseLimitParam(
            values = call.request.queryParameters.getAll("limit"),
            defaultLimit = LedgerRepository.DEFAULT_LIST_LIMIT,
            maxLimit = LedgerRepository.MAX_LIST_LIMIT,
        )
        val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
        val journal = ledger.getAccountJournal(accountId, limit = limit, offset = offset)
            ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("Account not found"))
        call.respond(HttpStatusCode.OK, journal)
    }
    patch("/api/v1/accounts/{id}/status") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@patch
        val id = call.parameters["id"] ?: return@patch call.respond(HttpStatusCode.BadRequest)
        val body = call.receive<BlockAccountRequest>()
        val updated = accounts.setBlocked(UUID.fromString(id), body.blocked, actor = actor)
        if (!updated) return@patch call.respond(HttpStatusCode.NotFound, mapOf("error" to "Account not found"))
        call.respond(HttpStatusCode.NoContent)
    }
    get("/api/v1/audit") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        val limit = parseLimitParam(
            values = call.request.queryParameters.getAll("limit"),
            defaultLimit = AuditRepository.DEFAULT_LIST_LIMIT,
            maxLimit = AuditRepository.MAX_LIST_LIMIT,
        )
        val actor = parseAuditFilterParam(
            name = "actor",
            values = call.request.queryParameters.getAll("actor"),
            pattern = AUDIT_ACTOR_FILTER_PATTERN,
        )
        val action = parseAuditFilterParam(
            name = "action",
            values = call.request.queryParameters.getAll("action"),
            pattern = AUDIT_ACTION_FILTER_PATTERN,
        )
        call.respond(HttpStatusCode.OK, audit.list(limit = limit, actor = actor, action = action))
    }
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
        val key = call.request.headers["Idempotency-Key"]
        call.respond(payments.pay(request, key, requestId = call.callId))
    }
    get("/api/v1/payments/{id}") {
        call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@get
        val paymentId = parseUuidOrNull(call.parameters["id"])
            ?: return@get call.respond(HttpStatusCode.BadRequest, ApiError("Invalid payment id"))
        val summary = payments.findSummary(paymentId)
            ?: return@get call.respond(HttpStatusCode.NotFound, ApiError("Payment not found"))
        call.respond(HttpStatusCode.OK, summary)
    }
    post("/api/v1/payments/{id}/refund") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@post
        val paymentId = parsePaymentUuid(call.parameters["id"], metrics)
            ?: return@post call.respond(HttpStatusCode.BadRequest, ApiError("Invalid payment id"))
        val parsedBody = receiveRefundBodyOrRespondError(call, metrics) ?: return@post
        val headerKey = call.request.headers["Idempotency-Key"]
        respondRefundOutcome(
            call,
            refunds.refund(paymentId, headerKey, parsedBody.request, actor = actor, requestId = call.callId),
        )
    }
}

private data class ParsedRefundBody(val request: RefundRequestDto?)

private fun parseUuidOrNull(rawId: String?): UUID? {
    if (rawId.isNullOrBlank()) return null
    return try {
        UUID.fromString(rawId)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun parsePaymentUuid(rawId: String?, metrics: LedgerMetrics?): UUID? {
    val parsed = parseUuidOrNull(rawId)
    if (parsed == null) {
        metrics?.recordRefundOutcome(RefundOutcomeMetric.INVALID)
    }
    return parsed
}

private val refundJson = Json { ignoreUnknownKeys = true; isLenient = true }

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
        val statusFilter = parseOutboxStatusParam(call.request.queryParameters.getAll("status"))
        val limit = parseLimitParam(
            values = call.request.queryParameters.getAll("limit"),
            defaultLimit = OutboxRepository.DEFAULT_LIST_LIMIT,
            maxLimit = OutboxRepository.MAX_LIST_LIMIT,
        )
        val offset = parseOffsetParam(call.request.queryParameters.getAll("offset"))
        val events = outbox.listSummaries(status = statusFilter, limit = limit, offset = offset)
        call.respond(
            HttpStatusCode.OK,
            OutboxEventListDto(events = events, statusFilter = statusFilter, limit = limit),
        )
    }
    post("/api/v1/admin/outbox/{id}/replay") {
        val actor = call.authorizeAdmin(adminAuthConfig, jwtClock, jwksCache) ?: return@post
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

private val ALLOWED_OUTBOX_STATUSES = OutboxEventStatus.entries.associateBy { it.name }
private val AUDIT_ACTOR_FILTER_PATTERN = Regex("^[A-Za-z0-9._:@-]{1,${AuditRepository.MAX_FILTER_LENGTH}}$")
private val AUDIT_ACTION_FILTER_PATTERN = Regex("^[A-Za-z0-9_:-]{1,${AuditRepository.MAX_FILTER_LENGTH}}$")

private fun parseOutboxStatusParam(values: List<String>?): OutboxEventStatus? {
    if (values == null) return null
    require(values.size == 1) { "status parameter must be specified at most once" }
    val raw = values.single()
    return ALLOWED_OUTBOX_STATUSES[raw]
        ?: throw IllegalArgumentException(
            "Invalid status '$raw'; allowed values: ${ALLOWED_OUTBOX_STATUSES.keys.joinToString(", ")}",
        )
}

private fun parseAuditFilterParam(name: String, values: List<String>?, pattern: Regex): String? {
    if (values == null) return null
    require(values.size == 1) { "$name parameter must be specified at most once" }
    val raw = values.single()
    require(pattern.matches(raw)) {
        "Invalid $name filter; must be 1..${AuditRepository.MAX_FILTER_LENGTH} allowed characters"
    }
    return raw
}

private fun parseLimitParam(values: List<String>?, defaultLimit: Int, maxLimit: Int): Int {
    if (values == null) return defaultLimit
    require(values.size == 1) { "limit parameter must be specified at most once" }
    val raw = values.single()
    val parsed = raw.toIntOrNull()
        ?: throw IllegalArgumentException(
            "Invalid limit '$raw'; must be an integer between 1 and $maxLimit",
        )
    require(parsed in 1..maxLimit) {
        "limit must be between 1 and $maxLimit"
    }
    return parsed
}

private fun parseOffsetParam(values: List<String>?): Long {
    if (values == null) return 0L
    require(values.size == 1) { "offset parameter must be specified at most once" }
    val raw = values.single()
    val parsed = raw.toLongOrNull()
        ?: throw IllegalArgumentException("Invalid offset '$raw'; must be a non-negative integer")
    require(parsed >= 0L) { "offset must be non-negative" }
    return parsed
}
