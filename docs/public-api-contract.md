# Public API Contract

This document records the stable public surface across `backend/` and `shared/` (chosen over adding `binary-compatibility-validator` until KMP + Wasm + Room plugin compatibility is validated across all CI targets).

## Backend REST Contracts

Formal schema: [openapi.yaml](./openapi.yaml)

| Method | Path | Headers | Notes |
| --- | --- | --- | --- |
| `GET` | `/health` | — | Executes `SELECT 1`; returns `200` `{"status":"ok","database":"up"}` or `503` `{"status":"degraded","database":"down"}` |
| `GET` | `/api/v1/accounts` | — | Lists accounts (`AccountDto[]`), including system contra-accounts |
| `GET` | `/api/v1/accounts/{id}` | — | Single account or `404` |
| `GET` | `/api/v1/accounts/{id}/statement` | — | Transactions newest first (`TransactionDto[]`) |
| `GET` | `/api/v1/accounts/{id}/journal` | — | Append-only double-entry journal entries and debit/credit totals (`AccountJournalDto`) or `404` |
| `POST` | `/api/v1/payments` | `Idempotency-Key` (optional; falls back to body `idempotencyKey`) | Atomic conditional debit (`amountCents > 0`) + transaction insert + balanced `journal_entries`/`ledger_lines` insert (`SUM(DEBIT) == SUM(CREDIT)`) + `outbox_events` insert; `400` on validation/insufficient funds/blocked/missing account, `409` on idempotency key payload mismatch |
| `PATCH` | `/api/v1/accounts/{id}/status` | — | Block/unblock account + audit trail |
| `GET` | `/api/v1/audit` | — | Audit events newest first (`AuditEventDto[]`) |

## Outbox & Webhook Contracts

- **Tables:** `outbox_events` (`OutboxEventsTable`), `journal_entries` (`JournalEntriesTable`), `ledger_lines` (`LedgerLinesTable`)
- **Double-entry invariant:** every journal entry enforces `lines.size >= 2`, `amount_cents > 0`, and `SUM(DEBIT) == SUM(CREDIT)` inside the same ACID transaction; PostgreSQL triggers block `UPDATE`/`DELETE` on `journal_entries` and `ledger_lines`
- **Multi-worker claiming:** `OutboxRepository.fetchPending` / `claimPending` use PostgreSQL `FOR UPDATE SKIP LOCKED` with lease advancement (`OUTBOX_LEASE_SECONDS`, default `30`), falling back cleanly to Exposed DSL on H2
- **Worker lifecycle:** optional background worker wired in `Application.kt` via `OUTBOX_WORKER_ENABLED=true` (default `false`), stopped cleanly on `ApplicationStopped`
- **Statuses:** `PENDING`, `SENT`, `FAILED`, `DEAD_LETTER`
- **Event type emitted on payment:** `payment.completed` with `PaymentCompletedPayload` JSON (`transactionId`, `accountId`, `amountCents`, `counterparty`, `idempotencyKey`, `newBalanceCents`, `occurredAtIso`)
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
