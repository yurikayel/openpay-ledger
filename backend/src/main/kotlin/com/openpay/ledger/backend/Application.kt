package com.openpay.ledger.backend

import com.openpay.ledger.backend.bff.AccountOverviewBff
import com.openpay.ledger.backend.cache.InMemoryTtlCache
import com.openpay.ledger.backend.cache.RedisResponseCache
import com.openpay.ledger.backend.cache.ResponseCache
import com.openpay.ledger.backend.db.DatabaseFactory
import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.RequestId
import com.openpay.ledger.backend.repo.IdempotencyConflictException
import com.openpay.ledger.backend.repo.LedgerRepository
import com.openpay.ledger.backend.repo.OutboxRepository
import com.openpay.ledger.backend.repo.PaymentRepository
import com.openpay.ledger.backend.repo.RefundRepository
import com.openpay.ledger.backend.routes.checkDatabaseConnection
import com.openpay.ledger.backend.routes.configureAccountRoutes
import com.openpay.ledger.backend.routes.configureAdminRoutes
import com.openpay.ledger.backend.routes.configureBffRoutes
import com.openpay.ledger.backend.routes.configureHealthRoutes
import com.openpay.ledger.backend.routes.configureMetricsRoutes
import com.openpay.ledger.backend.routes.configurePaymentRoutes
import com.openpay.ledger.backend.security.AdminAuth
import com.openpay.ledger.backend.security.AdminAuthConfig
import com.openpay.ledger.backend.security.HttpJwksFetcher
import com.openpay.ledger.backend.security.JwksKeyCache
import com.openpay.ledger.backend.security.JwtAuth
import com.openpay.ledger.backend.security.RateLimitConfig
import com.openpay.ledger.backend.security.RateLimitHttp
import com.openpay.ledger.backend.security.RateLimitHttp.installRateLimiter
import com.openpay.ledger.backend.security.TokenBucketRateLimiter
import com.openpay.ledger.backend.webhook.KtorWebhookTransport
import com.openpay.ledger.backend.webhook.OutboxWorker
import com.openpay.ledger.backend.webhook.OutboxWorkerConfig
import com.openpay.ledger.backend.webhook.WebhookDispatcher
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.util.UUID

@Serializable
data class ApiError(val error: String)

private val logger = LoggerFactory.getLogger("OpenPayApplication")

fun main() {
    DatabaseFactory.init()
    val workerConfig = OutboxWorkerConfig.fromEnv()
    val adminAuthConfig = AdminAuthConfig.fromEnv()
    val rateLimitConfig = RateLimitConfig.fromEnv()
    embeddedServer(Netty, port = 8080, host = "0.0.0.0") {
        module(
            outboxWorkerConfig = workerConfig,
            adminAuthConfig = adminAuthConfig,
            rateLimiter = TokenBucketRateLimiter(config = rateLimitConfig),
        )
    }.start(wait = true)
}

fun Application.module(
    outboxWorkerConfig: OutboxWorkerConfig = OutboxWorkerConfig.fromEnv(),
    dbHealthCheck: () -> Boolean = ::checkDatabaseConnection,
    outboxRepository: OutboxRepository = OutboxRepository(),
    metrics: LedgerMetrics = defaultLedgerMetrics(outboxRepository),
    adminAuthConfig: AdminAuthConfig = AdminAuthConfig.fromEnv(),
    accountOverviewBff: AccountOverviewBff? = null,
    redisUrl: String? = System.getenv("REDIS_URL"),
    jwtClock: () -> Long = JwtAuth::defaultClock,
    jwksCache: JwksKeyCache? = null,
    rateLimiter: TokenBucketRateLimiter = TokenBucketRateLimiter(config = RateLimitConfig.fromEnv()),
) {
    adminAuthConfig.logStartupPolicy(logger)
    rateLimiter.config.logStartupPolicy(logger)
    val resolvedJwksCache = resolveJwksCache(adminAuthConfig, jwksCache)
    val ledger = LedgerRepository()
    val (bff, ownedCache) = resolveBffAndCache(ledger, outboxRepository, metrics, accountOverviewBff, redisUrl)
    wireCacheLifecycle(ownedCache)
    configureHttpPlugins(metrics, rateLimiter)
    val payments = PaymentRepository(outbox = outboxRepository, ledger = ledger, metrics = metrics)
    val refunds = RefundRepository(outbox = outboxRepository, ledger = ledger, metrics = metrics)
    val auth = RouteAuthContext(adminAuthConfig, jwtClock, resolvedJwksCache)
    configureRoutes(RouteDeps(dbHealthCheck, metrics, bff, ledger, outboxRepository, payments, refunds, auth))
    wireOutboxWorker(outboxWorkerConfig, outboxRepository)
}

private data class RouteAuthContext(
    val config: AdminAuthConfig,
    val jwtClock: () -> Long,
    val jwksCache: JwksKeyCache?,
)

private data class RouteDeps(
    val dbHealthCheck: () -> Boolean,
    val metrics: LedgerMetrics,
    val bff: AccountOverviewBff,
    val ledger: LedgerRepository,
    val outbox: OutboxRepository,
    val payments: PaymentRepository,
    val refunds: RefundRepository,
    val auth: RouteAuthContext,
)

private fun Application.configureRoutes(deps: RouteDeps) {
    routing {
        configureHealthRoutes(dbHealthCheck = deps.dbHealthCheck)
        configureMetricsRoutes(metrics = deps.metrics)
        configureBffRoutes(bff = deps.bff)
        configureAccountRoutes(deps.auth.config, deps.auth.jwtClock, deps.auth.jwksCache)
        configurePaymentRoutes(deps.payments, deps.refunds, deps.metrics, deps.auth.config, deps.auth.jwtClock, deps.auth.jwksCache)
        configureAdminRoutes(deps.ledger, deps.outbox, deps.metrics, deps.auth.config, deps.auth.jwtClock, deps.auth.jwksCache)
    }
}

private fun resolveJwksCache(config: AdminAuthConfig, provided: JwksKeyCache?): JwksKeyCache? =
    provided ?: config.jwt.normalizedJwksUrl?.let { url ->
        JwksKeyCache(
            fetcher = HttpJwksFetcher(url),
            cacheTtlSeconds = config.jwt.jwksCacheTtlSeconds,
        )
    }

private fun Application.wireCacheLifecycle(ownedCache: AutoCloseable?) {
    if (ownedCache != null) {
        monitor.subscribe(ApplicationStopping) {
            ownedCache.close()
        }
    }
}

private fun Application.configureHttpPlugins(metrics: LedgerMetrics, rateLimiter: TokenBucketRateLimiter) {
    install(MicrometerMetrics) { registry = metrics.registry }
    configureRequestCorrelationAndLogging()
    metrics.ensureRegistered()
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; isLenient = true })
    }
    configureCors()
    configureStatusPages()
    installRateLimiter(limiter = rateLimiter, metrics = metrics)
}

private fun Application.configureCors() {
    install(CORS) {
        listOf(4200, 8080, 8081, 8082, 3000, 5173).forEach { port ->
            allowHost("localhost:$port", schemes = listOf("http"))
            allowHost("127.0.0.1:$port", schemes = listOf("http"))
        }
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("Idempotency-Key")
        allowHeader(AdminAuth.HEADER_ADMIN_API_KEY)
        allowHeader(AdminAuth.HEADER_ADMIN_ACTOR)
        allowHeader(RequestId.HEADER_NAME)
        exposeHeader(RequestId.HEADER_NAME)
        exposeHeader("X-Cache")
        exposeHeader(RateLimitHttp.HEADER_LIMIT)
        exposeHeader(RateLimitHttp.HEADER_REMAINING)
        exposeHeader(RateLimitHttp.HEADER_RETRY_AFTER)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Options)
    }
}

private fun Application.configureStatusPages() {
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ApiError(cause.message ?: "Bad request"))
        }
        exception<IdempotencyConflictException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ApiError(cause.message ?: "Idempotency key conflict"))
        }
        exception<Throwable> { call, cause ->
            logger.error("Unhandled request error", cause)
            call.respond(HttpStatusCode.InternalServerError, ApiError("Internal server error"))
        }
    }
}

private fun Application.configureRequestCorrelationAndLogging() {
    install(CallId) {
        retrieve { call -> RequestId.extractFromHeaders(call.request.headers) }
        generate { UUID.randomUUID().toString() }
        verify { callId -> RequestId.isValid(callId) }
        replyToHeader(RequestId.HEADER_NAME)
    }
    install(CallLogging) {
        level = Level.INFO
        callIdMdc(RequestId.MDC_KEY)
        format { call ->
            RequestId.formatAccessLog(
                requestId = call.callId,
                method = call.request.httpMethod.value,
                path = call.request.path(),
                status = call.response.status()?.value,
                durationMs = call.processingTimeMillis(),
            )
        }
    }
}

private fun resolveBffAndCache(
    ledger: LedgerRepository,
    outbox: OutboxRepository,
    metrics: LedgerMetrics,
    providedBff: AccountOverviewBff?,
    redisUrl: String?,
): Pair<AccountOverviewBff, AutoCloseable?> {
    if (providedBff != null) return providedBff to null
    val cache: ResponseCache = resolveResponseCache(redisUrl = redisUrl, metrics = metrics)
    val bff = AccountOverviewBff.create(
        ledger = ledger,
        outbox = outbox,
        cache = cache,
        metrics = metrics,
    )
    return bff to (cache as? AutoCloseable)
}

private fun resolveResponseCache(redisUrl: String?, metrics: LedgerMetrics): ResponseCache {
    if (redisUrl.isNullOrBlank()) {
        logger.info("BFF response cache: InMemoryTtlCache (REDIS_URL unset)")
        return InMemoryTtlCache()
    }
    logger.info("BFF response cache: RedisResponseCache (timeout={}ms)", RedisResponseCache.DEFAULT_COMMAND_TIMEOUT_MS)
    return RedisResponseCache.fromUrl(redisUrl = redisUrl, metrics = metrics)
}

private fun defaultLedgerMetrics(outbox: OutboxRepository): LedgerMetrics = LedgerMetrics(
    outboxPendingProvider = {
        outbox.countByStatus(listOf(OutboxEventStatus.PENDING, OutboxEventStatus.FAILED))
    },
    outboxDlqProvider = {
        outbox.countByStatus(listOf(OutboxEventStatus.DEAD_LETTER))
    },
)

private fun Application.wireOutboxWorker(config: OutboxWorkerConfig, outbox: OutboxRepository) {
    if (!config.enabled) {
        logger.info("OutboxWorker disabled (OUTBOX_WORKER_ENABLED != true)")
        return
    }
    val transport = KtorWebhookTransport.create(targetUrl = config.targetUrl)
    val dispatcher = WebhookDispatcher(
        outbox = outbox,
        transport = transport,
        signingSecret = config.signingSecret,
        leaseSeconds = config.leaseSeconds,
    )
    val worker = OutboxWorker(
        dispatcher = dispatcher,
        pollIntervalMs = config.pollIntervalMs,
        batchSize = config.batchSize,
        onClose = { transport.close() },
    )
    worker.start(this)
    monitor.subscribe(ApplicationStopped) {
        worker.stop()
    }
}
