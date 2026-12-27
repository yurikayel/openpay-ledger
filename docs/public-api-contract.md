# Public API Contract

This document records the stable public surface across `backend/` and `shared/` (chosen over adding `binary-compatibility-validator` until KMP + Wasm + Room plugin compatibility is validated across all CI targets).

## Backend REST Contracts

| Method | Path | Headers | Notes |
| --- | --- | --- | --- |
| `GET` | `/health` | — | Returns `{"status":"ok"}` |
| `GET` | `/api/v1/accounts` | — | Lists accounts (`AccountDto[]`) |
| `GET` | `/api/v1/accounts/{id}` | — | Single account or `404` |
| `GET` | `/api/v1/accounts/{id}/statement` | — | Transactions newest first (`TransactionDto[]`) |
| `POST` | `/api/v1/payments` | `Idempotency-Key` (optional; falls back to body `idempotencyKey`) | Atomic conditional debit (`amountCents > 0`) + transaction insert + `outbox_events` insert; `400` on validation/insufficient funds/blocked/missing account, `409` on idempotency key payload mismatch |
| `PATCH` | `/api/v1/accounts/{id}/status` | — | Block/unblock account + audit trail |
| `GET` | `/api/v1/audit` | — | Audit events newest first (`AuditEventDto[]`) |

## Outbox & Webhook Contracts

- **Table:** `outbox_events` (`OutboxEventsTable`)
- **Statuses:** `PENDING`, `SENT`, `FAILED`, `DEAD_LETTER`
- **Event type emitted on payment:** `payment.completed` with `PaymentCompletedPayload` JSON (`transactionId`, `accountId`, `amountCents`, `counterparty`, `idempotencyKey`, `newBalanceCents`, `occurredAtIso`)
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
