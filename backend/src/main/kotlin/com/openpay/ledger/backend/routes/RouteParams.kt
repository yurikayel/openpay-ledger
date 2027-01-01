package com.openpay.ledger.backend.routes

import com.openpay.ledger.backend.model.OutboxEventStatus
import com.openpay.ledger.backend.observability.LedgerMetrics
import com.openpay.ledger.backend.observability.RefundOutcomeMetric
import com.openpay.ledger.backend.repo.AuditRepository
import java.util.UUID

private val ALLOWED_OUTBOX_STATUSES = OutboxEventStatus.entries.associateBy { it.name }
internal val AUDIT_ACTOR_FILTER_PATTERN = Regex("^[A-Za-z0-9._:@-]{1,${AuditRepository.MAX_FILTER_LENGTH}}$")
internal val AUDIT_ACTION_FILTER_PATTERN = Regex("^[A-Za-z0-9_:-]{1,${AuditRepository.MAX_FILTER_LENGTH}}$")

internal fun parseUuidOrNull(rawId: String?): UUID? {
    if (rawId.isNullOrBlank()) return null
    return try {
        UUID.fromString(rawId)
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun parsePaymentUuid(rawId: String?, metrics: LedgerMetrics?): UUID? {
    val parsed = parseUuidOrNull(rawId)
    if (parsed == null) {
        metrics?.recordRefundOutcome(RefundOutcomeMetric.INVALID)
    }
    return parsed
}

internal fun parseOutboxStatusParam(values: List<String>?): OutboxEventStatus? {
    if (values == null) return null
    require(values.size == 1) { "status parameter must be specified at most once" }
    val raw = values.single()
    return ALLOWED_OUTBOX_STATUSES[raw]
        ?: throw IllegalArgumentException(
            "Invalid status '$raw'; allowed values: ${ALLOWED_OUTBOX_STATUSES.keys.joinToString(", ")}",
        )
}

internal fun parseAuditFilterParam(name: String, values: List<String>?, pattern: Regex): String? {
    if (values == null) return null
    require(values.size == 1) { "$name parameter must be specified at most once" }
    val raw = values.single()
    require(pattern.matches(raw)) {
        "Invalid $name filter; must be 1..${AuditRepository.MAX_FILTER_LENGTH} allowed characters"
    }
    return raw
}

internal fun parseLimitParam(values: List<String>?, defaultLimit: Int, maxLimit: Int): Int {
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

internal fun parseOffsetParam(values: List<String>?): Long {
    if (values == null) return 0L
    require(values.size == 1) { "offset parameter must be specified at most once" }
    val raw = values.single()
    val parsed = raw.toLongOrNull()
        ?: throw IllegalArgumentException("Invalid offset '$raw'; must be a non-negative integer")
    require(parsed >= 0L) { "offset must be non-negative" }
    return parsed
}
