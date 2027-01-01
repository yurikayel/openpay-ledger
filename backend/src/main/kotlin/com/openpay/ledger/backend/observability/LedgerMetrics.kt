package com.openpay.ledger.backend.observability

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

enum class PaymentOutcome(val tagValue: String) {
    ACCEPTED("accepted"),
    IDEMPOTENT("idempotent"),
    INSUFFICIENT_FUNDS("insufficient_funds"),
    CONFLICT("conflict"),
    INVALID("invalid"),
}

enum class RefundOutcomeMetric(val tagValue: String) {
    ACCEPTED("accepted"),
    IDEMPOTENT("idempotent"),
    CONFLICT("conflict"),
    NOT_FOUND("not_found"),
    INVALID("invalid"),
}

enum class BffCacheOutcome(val tagValue: String) {
    HIT("hit"),
    MISS("miss"),
}

enum class BffSection(val tagValue: String) {
    STATEMENT("statement"),
    JOURNAL("journal"),
    OUTBOX("outbox"),
}

enum class BffCacheBackend(val tagValue: String) {
    REDIS("redis"),
}

enum class BffCacheOp(val tagValue: String) {
    GET("get"),
    PUT("put"),
    INVALIDATE("invalidate"),
}

class LedgerMetrics(
    val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    private val outboxPendingProvider: () -> Long = { 0L },
    private val outboxDlqProvider: () -> Long = { 0L },
) {
    private var paymentCounters: Map<PaymentOutcome, Counter>? = null
    private var refundCounters: Map<RefundOutcomeMetric, Counter>? = null
    private var bffRequestCounters: Map<Pair<BffCacheOutcome, Boolean>, Counter>? = null
    private var bffDegradedSectionCounters: Map<BffSection, Counter>? = null
    private var bffCacheErrorCounters: Map<Pair<BffCacheBackend, BffCacheOp>, Counter>? = null
    private var creditsCounter: Counter? = null
    private var outboxReplayedCounter: Counter? = null
    private var rateLimitRejectedCounter: Counter? = null
    private var gaugesRegistered: Boolean = false

    @Synchronized
    fun ensureRegistered() {
        registerPaymentCounters()
        registerRefundCounters()
        registerBffRequestCounters()
        registerBffDegradedSectionCounters()
        registerBffCacheErrorCounters()
        registerRateLimitCounter()
        registerCreditsCounter()
        registerOutboxReplayedCounter()
        registerOutboxGauges()
    }

    fun recordPaymentOutcome(outcome: PaymentOutcome) {
        ensureRegistered()
        paymentCounters!!.getValue(outcome).increment()
    }

    fun recordRefundOutcome(outcome: RefundOutcomeMetric) {
        ensureRegistered()
        refundCounters!!.getValue(outcome).increment()
    }

    fun recordCredit() {
        ensureRegistered()
        creditsCounter!!.increment()
    }

    fun recordOutboxReplay() {
        ensureRegistered()
        outboxReplayedCounter!!.increment()
    }

    fun recordBffRequest(cacheOutcome: BffCacheOutcome, partial: Boolean) {
        ensureRegistered()
        bffRequestCounters!!.getValue(cacheOutcome to partial).increment()
    }

    fun recordBffDegradedSection(section: BffSection) {
        ensureRegistered()
        bffDegradedSectionCounters!!.getValue(section).increment()
    }

    fun recordBffCacheError(backend: BffCacheBackend, op: BffCacheOp) {
        ensureRegistered()
        bffCacheErrorCounters!!.getValue(backend to op).increment()
    }

    fun recordRateLimitRejected() {
        ensureRegistered()
        rateLimitRejectedCounter!!.increment()
    }

    private fun registerPaymentCounters() {
        if (paymentCounters != null) return
        paymentCounters = PaymentOutcome.entries.associateWith { outcome ->
            Counter.builder("openpay_payments_total")
                .description("Total payment attempts grouped by outcome")
                .tag("outcome", outcome.tagValue)
                .register(registry)
        }
    }

    private fun registerRefundCounters() {
        if (refundCounters != null) return
        refundCounters = RefundOutcomeMetric.entries.associateWith { outcome ->
            Counter.builder("openpay_refunds_total")
                .description("Total refund attempts grouped by status")
                .tag("status", outcome.tagValue)
                .register(registry)
        }
    }

    private fun registerBffRequestCounters() {
        if (bffRequestCounters != null) return
        bffRequestCounters = buildMap {
            for (cache in BffCacheOutcome.entries) {
                for (partial in listOf(false, true)) {
                    put(
                        cache to partial,
                        Counter.builder("openpay_bff_requests_total")
                            .description("Total BFF overview requests grouped by cache outcome and partial status")
                            .tag("cache", cache.tagValue)
                            .tag("partial", partial.toString())
                            .register(registry),
                    )
                }
            }
        }
    }

    private fun registerBffDegradedSectionCounters() {
        if (bffDegradedSectionCounters != null) return
        bffDegradedSectionCounters = BffSection.entries.associateWith { section ->
            Counter.builder("openpay_bff_degraded_sections_total")
                .description("Total degraded non-critical sections in BFF overview responses")
                .tag("section", section.tagValue)
                .register(registry)
        }
    }

    private fun registerRateLimitCounter() {
        if (rateLimitRejectedCounter != null) return
        rateLimitRejectedCounter = Counter.builder("openpay_rate_limit_rejected_total")
            .description("Total API requests rejected by rate limiting (HTTP 429)")
            .register(registry)
    }

    private fun registerCreditsCounter() {
        if (creditsCounter != null) return
        creditsCounter = Counter.builder("openpay_credits_total")
            .description("Total accepted account credit operations")
            .register(registry)
    }

    private fun registerOutboxReplayedCounter() {
        if (outboxReplayedCounter != null) return
        outboxReplayedCounter = Counter.builder("openpay_outbox_replayed_total")
            .description("Total dead-letter outbox events manually replayed")
            .register(registry)
    }

    private fun registerOutboxGauges() {
        if (gaugesRegistered) return
        // Bind gauges to `this` so providers remain strongly referenced while LedgerMetrics is alive.
        Gauge.builder("openpay_outbox_pending", this) { m -> readGaugeSafely(m.outboxPendingProvider) }
            .description("Current count of pending or retryable failed outbox events")
            .register(registry)
        Gauge.builder("openpay_outbox_dlq", this) { m -> readGaugeSafely(m.outboxDlqProvider) }
            .description("Current count of dead-letter outbox events")
            .register(registry)
        gaugesRegistered = true
    }

    private fun registerBffCacheErrorCounters() {
        if (bffCacheErrorCounters != null) return
        bffCacheErrorCounters = buildMap {
            for (backend in BffCacheBackend.entries) {
                for (op in BffCacheOp.entries) {
                    put(
                        backend to op,
                        Counter.builder("openpay_bff_cache_errors_total")
                            .description("Total BFF cache operation errors grouped by backend and operation")
                            .tag("backend", backend.tagValue)
                            .tag("op", op.tagValue)
                            .register(registry),
                    )
                }
            }
        }
    }

    fun scrape(): String {
        ensureRegistered()
        return registry.scrape()
    }

    private fun readGaugeSafely(provider: () -> Long): Double = try {
        provider().toDouble()
    } catch (_: Throwable) {
        Double.NaN
    }
}
