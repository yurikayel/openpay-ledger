# Security Policy

## Supported Scope

Security fixes apply to the default branch (`master`) of this repository. This project is a reference architecture and demonstration monorepo; review all configuration defaults before exposing any deployment to untrusted networks.

## Security Controls

### Fail-Closed Administrative Authentication
- Administrative endpoints (`GET /api/v1/payments/{id}`, `POST /api/v1/payments/{id}/refund`, `GET /api/v1/audit`, `GET /api/v1/admin/reconcile`, `GET /api/v1/admin/outbox`, `POST /api/v1/admin/outbox/{id}/replay`, and `PATCH /api/v1/accounts/{id}/status`) require `X-Admin-Api-Key`.
- `GET /api/v1/payments/{id}` returns only a safe operational summary (`id`, `accountId`, `type`, `amountCents`, `status`, `counterparty`, `createdAt`) and omits internal fields such as `idempotencyKey`.
- `GET /api/v1/audit` is bounded (`limit` `1..200`, default `50`) and strictly validates optional exact-match `actor` / `action` filters against duplicate, blank, oversized, or disallowed characters (`400 Bad Request`).
- When `OPENPAY_ADMIN_API_KEY` is unset, the backend **fails closed** and returns `503 Service Unavailable` unless `OPENPAY_ALLOW_INSECURE_ADMIN=true` is explicitly configured for local development.
- Keys are verified in constant time using SHA-256 digests and `MessageDigest.isEqual` to avoid leaking key contents or length via timing differences.
- Optional `X-Admin-Actor` values are sanitized to `[A-Za-z0-9._:@-]` and capped at 64 characters before being persisted in `audit_events`.
- Override the non-secret example key in `docker-compose.yml` (`dev-only-change-me`) in any shared or deployed environment, and restrict `/metrics` at the ingress/network layer.

### HMAC-SHA256 Webhook Signing
- Outbound webhook deliveries emitted by `OutboxWorker` carry `X-OpenPay-Signature: sha256=<hex>`, computed with HMAC-SHA256 over the raw JSON payload using `WEBHOOK_SIGNING_SECRET`.
- Signature verification (`HmacSigner.verify`) compares expected and provided values with constant-time `MessageDigest.isEqual`.

### Append-Only Double-Entry Ledger
- PostgreSQL 16 migrations (`V2__double_entry.sql`) attach `BEFORE UPDATE OR DELETE` triggers (`prevent_ledger_mutation()`) to `journal_entries` and `ledger_lines`, enforcing append-only immutability at the database layer.
- Every posting validates `SUM(DEBIT) == SUM(CREDIT)` inside the same ACID transaction as the balance update and outbox event insert.
- Compensating refunds (`POST /api/v1/payments/{id}/refund`) never update or delete existing ledger rows; they transition `transactions.status` atomically (`COMPLETED -> REFUNDED`) and append a balanced `REFUND` journal entry (`DEBIT clearing`, `CREDIT customer`), emitting both `PAYMENT_REFUNDED` outbox and audit events with sanitized actor attribution.

### Conditional Debit Updates & Idempotency
- Debits execute a single atomic conditional update:
  `UPDATE accounts SET balance = balance - ? WHERE id = ? AND status = 'ACTIVE' AND balance >= ?`
  preventing lost updates, overdrafts, and debits against blocked accounts under concurrent contention.
- `Idempotency-Key` enforces payload consistency (`409 Conflict` on mismatch) and resolves concurrent unique-key (`23505`) races safely.

### Correlation ID & Anti-Log-Injection (`X-Request-Id`)
- Incoming `X-Request-Id` headers are strictly validated against `^[A-Za-z0-9._-]{1,64}$`.
- Missing, duplicated, oversized, or malformed values (including CRLF/control characters) are silently replaced with a server-generated UUID before entering MDC, structured access logs, response headers, or `payment.completed` outbox payloads.
- Structured access logs record only `requestId`, `method`, `path` (control characters sanitized, no query string), `status`, and `durationMs`. Authentication headers (`X-Admin-Api-Key`) and request/response bodies are never logged.

## Reporting a Vulnerability

Do **not** open a public issue containing exploit details, credentials, or sensitive payloads.

Please report suspected vulnerabilities privately through GitHub Security Advisories for this repository (Security tab → "Report a vulnerability"). Include:
- Affected module or endpoint
- Steps to reproduce or minimal proof of concept
- Impact assessment and suggested remediation (if available)

A response will be provided on a best-effort basis via the private advisory thread.
