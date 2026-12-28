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

class LedgerMetrics(
    val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT),
    outboxPendingProvider: () -> Long = { 0L },
    outboxDlqProvider: () -> Long = { 0L },
) {
    private val paymentCounters: Map<PaymentOutcome, Counter> = PaymentOutcome.entries.associateWith { outcome ->
        Counter.builder("openpay_payments_total")
            .description("Total payment attempts grouped by outcome")
            .tag("outcome", outcome.tagValue)
            .register(registry)
    }

    private val creditsCounter: Counter = Counter.builder("openpay_credits_total")
        .description("Total accepted account credit operations")
        .register(registry)

    init {
        Gauge.builder("openpay_outbox_pending", outboxPendingProvider) { provider ->
            readGaugeSafely(provider)
        }
            .description("Current count of pending or retryable failed outbox events")
            .register(registry)

        Gauge.builder("openpay_outbox_dlq", outboxDlqProvider) { provider ->
            readGaugeSafely(provider)
        }
            .description("Current count of dead-letter outbox events")
            .register(registry)
    }

    fun recordPaymentOutcome(outcome: PaymentOutcome) {
        paymentCounters.getValue(outcome).increment()
    }

    fun recordCredit() {
        creditsCounter.increment()
    }

    fun scrape(): String = registry.scrape()

    private fun readGaugeSafely(provider: () -> Long): Double = try {
        provider().toDouble()
    } catch (_: Throwable) {
        Double.NaN
    }
}
