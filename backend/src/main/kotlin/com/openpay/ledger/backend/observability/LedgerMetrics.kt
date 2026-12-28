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

class LedgerMetrics(
    val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    private val outboxPendingProvider: () -> Long = { 0L },
    private val outboxDlqProvider: () -> Long = { 0L },
) {
    private var paymentCounters: Map<PaymentOutcome, Counter>? = null
    private var refundCounters: Map<RefundOutcomeMetric, Counter>? = null
    private var creditsCounter: Counter? = null
    private var outboxReplayedCounter: Counter? = null
    private var gaugesRegistered: Boolean = false

    @Synchronized
    fun ensureRegistered() {
        if (paymentCounters == null) {
            paymentCounters = PaymentOutcome.entries.associateWith { outcome ->
                Counter.builder("openpay_payments_total")
                    .description("Total payment attempts grouped by outcome")
                    .tag("outcome", outcome.tagValue)
                    .register(registry)
            }
        }
        if (refundCounters == null) {
            refundCounters = RefundOutcomeMetric.entries.associateWith { outcome ->
                Counter.builder("openpay_refunds_total")
                    .description("Total refund attempts grouped by status")
                    .tag("status", outcome.tagValue)
                    .register(registry)
            }
        }
        if (creditsCounter == null) {
            creditsCounter = Counter.builder("openpay_credits_total")
                .description("Total accepted account credit operations")
                .register(registry)
        }
        if (outboxReplayedCounter == null) {
            outboxReplayedCounter = Counter.builder("openpay_outbox_replayed_total")
                .description("Total dead-letter outbox events manually replayed")
                .register(registry)
        }
        if (!gaugesRegistered) {
            // Bind gauges to `this` so providers remain strongly referenced while LedgerMetrics is alive.
            Gauge.builder("openpay_outbox_pending", this) { m -> readGaugeSafely(m.outboxPendingProvider) }
                .description("Current count of pending or retryable failed outbox events")
                .register(registry)

            Gauge.builder("openpay_outbox_dlq", this) { m -> readGaugeSafely(m.outboxDlqProvider) }
                .description("Current count of dead-letter outbox events")
                .register(registry)
            gaugesRegistered = true
        }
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
