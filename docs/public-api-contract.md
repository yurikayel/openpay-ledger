# Public API Contract

This document records the stable public surface across `backend/` and `shared/` (chosen over adding `binary-compatibility-validator` until KMP + Wasm + Room plugin compatibility is validated across all CI targets).

## Backend REST Contracts

Formal schema: [openapi.yaml](./openapi.yaml)

| Method | Path | Headers | Notes |
| --- | --- | --- | --- |
| `GET` | `/health` | — | Executes `SELECT 1`; returns `200` `{"status":"ok","database":"up"}` or `503` `{"status":"degraded","database":"down"}` |
| `GET` | `/health/live` | — | Kubernetes liveness probe; returns `200` `{"status":"ok"}` whenever the Netty event loop is alive (no DB query) |
| `GET` | `/health/ready` | — | Kubernetes readiness probe; executes `SELECT 1` and returns `200` `{"status":"ok","database":"up"}` or `503` `{"status":"degraded","database":"down"}` |
| `GET` | `/metrics` | — | Prometheus text exposition format (`0.0.4`) with JVM/Ktor and OpenPay business metrics (`openpay_payments_total`, `openpay_refunds_total`, `openpay_credits_total`, `openpay_outbox_pending`, `openpay_outbox_dlq`, `openpay_outbox_replayed_total`, `openpay_bff_requests_total`, `openpay_bff_degraded_sections_total`) |
| `GET` | `/api/v1/bff/accounts/{id}/overview` | — | Public read (matching `/statement` and `/journal`) aggregating account summary (critical, `404` if missing), recent bounded transactions (`limit` `1..50`, default `10`), full-account ledger totals, and outbox event counts in parallel with per-section `withTimeout` + `CircuitBreaker` graceful fallback (`partial: true`, `degradedSections`). Uses pluggable `ResponseCache` (default: bounded `InMemoryTtlCache`, 5s TTL; Redis is a future adapter) with `X-Cache: HIT|MISS` and `Cache-Control: private, max-age=5` (`no-store` when `partial: true`, never cached); `400` on bad UUID or invalid/duplicate/out-of-range `limit` |
| `GET` | `/api/v1/accounts` | — | Lists accounts (`AccountDto[]`), including system contra-accounts |
| `GET` | `/api/v1/accounts/{id}` | — | Single account or `404` |
| `GET` | `/api/v1/accounts/{id}/statement` | — | Transactions newest first (`TransactionDto[]`), ordered `created_at DESC, id DESC`; optional query params `limit` (`1..200`, default `50`) and `offset` (`>= 0`, default `0`); `400` on invalid/duplicate/out-of-range params, `404` unknown account |
| `GET` | `/api/v1/accounts/{id}/journal` | — | Append-only double-entry journal entries and full-account debit/credit totals (`AccountJournalDto`), entries ordered `created_at DESC, id DESC`; optional query params `limit` (`1..200`, default `50`) and `offset` (`>= 0`, default `0`); `debitTotalCents` and `creditTotalCents` always reflect all persisted lines for the account; `400` on invalid/duplicate/out-of-range params, `404` unknown account |
| `POST` | `/api/v1/payments` | `Idempotency-Key` (optional; falls back to body `idempotencyKey`), `X-Request-Id` (optional) | Atomic conditional debit (`amountCents > 0`) + transaction insert + balanced `journal_entries`/`ledger_lines` insert (`SUM(DEBIT) == SUM(CREDIT)`) + `outbox_events` insert; `400` on validation/insufficient funds/blocked/missing account, `409` on idempotency key payload mismatch |
| `GET` | `/api/v1/payments/{id}` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`) | Payment summary (`PaymentSummaryDto`: `id`, `accountId`, `type`, `amountCents`, `status`, `counterparty`, `createdAt`; omits `idempotencyKey`); `400` bad UUID, `401`/`403`/`503` auth, `404` unknown payment |
| `POST` | `/api/v1/payments/{id}/refund` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`), `X-Admin-Actor` (optional; API key only), `Idempotency-Key` (optional; falls back to body `idempotencyKey`), `X-Request-Id` (optional) | Atomic conditional `COMPLETED -> REFUNDED` update + compensating `REFUND` journal entry (`DEBIT clearing`, `CREDIT account`) + balance reversal + `PAYMENT_REFUNDED` outbox event (with `requestId`) + `PAYMENT_REFUNDED` audit event (`400` bad UUID/body/key, `401`/`403`/`503` auth, `404` unknown payment, `409` already refunded/non-refundable/key conflict) |
| `PATCH` | `/api/v1/accounts/{id}/status` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`), `X-Admin-Actor` (optional; API key only) | Block/unblock account + audit trail (`401` missing/invalid/expired credentials, `403` invalid key or missing `ledger:admin` scope, `503` unconfigured) |
| `GET` | `/api/v1/audit` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`) | Audit events newest first (`AuditEventDto[]`), ordered `created_at DESC, id DESC`; optional query params `limit` (`1..200`, default `50`), `actor`, and `action` (validated exact match; `400` on invalid or duplicate values) |
| `GET` | `/api/v1/admin/reconcile` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`) | Reconciles `accounts.balance` against `ledger_lines` and global debit/credit totals (`ReconciliationReportDto`) |
| `GET` | `/api/v1/admin/outbox` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`) | Lists safe outbox summaries (`OutboxEventListDto`, omitting raw `payload` and truncating `lastError` to 500 chars), ordered `created_at DESC, id DESC`; optional query params `status` (`PENDING`, `SENT`, `FAILED`, `DEAD_LETTER`), `limit` (`1..200`, default `50`), and `offset` (`>= 0`, default `0`), returning `400` on invalid/duplicate values |
| `POST` | `/api/v1/admin/outbox/{id}/replay` | `X-Admin-Api-Key` or `Authorization: Bearer <jwt>` (fail-closed `503`), `X-Admin-Actor` (optional; API key only) | Atomically requeues a `DEAD_LETTER` outbox event to `PENDING` (`attempts = 0`, `last_error = null`), writes an `OUTBOX_REPLAY` audit event, and increments `openpay_outbox_replayed_total` (`404` unknown id, `409` non-`DEAD_LETTER`) |

## Outbox & Webhook Contracts

- **Tables:** `outbox_events` (`OutboxEventsTable`), `journal_entries` (`JournalEntriesTable`), `ledger_lines` (`LedgerLinesTable`)
- **Double-entry invariant:** every journal entry enforces `lines.size >= 2`, `amount_cents > 0`, and `SUM(DEBIT) == SUM(CREDIT)` inside the same ACID transaction; PostgreSQL triggers block `UPDATE`/`DELETE` on `journal_entries` and `ledger_lines`
- **Multi-worker claiming:** `OutboxRepository.fetchPending` / `claimPending` use PostgreSQL `FOR UPDATE SKIP LOCKED` with lease advancement (`OUTBOX_LEASE_SECONDS`, default `30`), falling back cleanly to Exposed DSL on H2
- **Worker lifecycle:** optional background worker wired in `Application.kt` via `OUTBOX_WORKER_ENABLED=true` (default `false`), stopped cleanly on `ApplicationStopped`
- **Statuses:** `PENDING`, `SENT`, `FAILED`, `DEAD_LETTER`
- **Event types emitted:** `payment.completed` with `PaymentCompletedPayload` JSON (`transactionId`, `accountId`, `amountCents`, `counterparty`, `idempotencyKey`, `newBalanceCents`, `occurredAtIso`, `requestId`) and `PAYMENT_REFUNDED` with `PaymentRefundedPayload` JSON (`paymentId`, `refundJournalEntryId`, `accountId`, `amountCents`, `idempotencyKey`, `newBalanceCents`, `reason`, `occurredAtIso`, `requestId`)
- **HTTP headers:** `X-OpenPay-Signature`, `X-OpenPay-Event-Id`, `X-OpenPay-Event-Type`
- **Signature header format:** `sha256=<lowercase hex HMAC-SHA256(secret, payload)>`
- **Verification:** constant-time `MessageDigest.isEqual` after prefix check
- **Backoff schedule:** deterministic jitter-free `min(maxDelayMs, baseDelayMs * 2^(attempt - 1))`
- **DLQ transition:** when `attemptsAfterFailure >= maxAttempts`

## KMP Shared SDK Contracts (`shared/src/commonMain`)

- Package `com.openpay.ledger.domain.model`: `Account`, `AccountStatus`, `Transaction`, `TransactionType`, `PaymentRequest`, `PaymentResult`
- Package `com.openpay.ledger.domain.repository`: `AccountRepository`, `StatementRepository`, `PaymentRepository`
- Package `com.openpay.ledger.data.offline`:
  - `QueuedPaymentStatus` (`PENDING`, `DEAD_LETTER`)
  - `OfflineRetryPolicy` (`baseDelayMs`, `maxDelayMs`, `maxAttempts`, `delayMillis`)
  - `QueuedPayment` (serializable envelope preserving `request.idempotencyKey`, `attemptCount`, `nextRetryEpochMs`, `status`, `lastError`)
  - `OfflineQueueSnapshot` (serializable wrapper for `exportJson` / `importJson`)
  - `OfflinePaymentQueue` (`enqueue`, `nextReady`, `readyBatch`, `dequeue`, `markFailure`, `markDeadLetter`, `pendingCount`, `deadLetterItems`, `allItems`, `exportJson`, `importJson`)
