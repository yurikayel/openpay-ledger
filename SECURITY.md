# Security Policy

## Supported Scope

Security fixes apply to the default branch (`master`) of this repository. This project is a reference architecture and demonstration monorepo; review all configuration defaults before exposing any deployment to untrusted networks.

## Security Controls

### Fail-Closed Administrative Authentication (API Key + OAuth2/OIDC HS256 & RS256/JWKS JWT)
- Administrative endpoints (`GET /api/v1/payments/{id}`, `POST /api/v1/payments/{id}/refund`, `GET /api/v1/audit`, `GET /api/v1/admin/reconcile`, `GET /api/v1/admin/outbox`, `POST /api/v1/admin/outbox/{id}/replay`, and `PATCH /api/v1/accounts/{id}/status`) accept **either**:
  - `X-Admin-Api-Key` matching `OPENPAY_ADMIN_API_KEY` (verified in constant time using SHA-256 digests and `MessageDigest.isEqual`), **or**
  - `Authorization: Bearer <jwt>` verified using pure-JDK `security/JwtAuth.kt` and `security/JwksKeyCache.kt` (zero external dependencies required) with either:
    - **HS256** shared secret via `OPENPAY_JWT_SECRET` (recommended >= 32 random bytes), **or**
    - **OIDC RS256** public keys fetched from `OPENPAY_JWT_JWKS_URL` into a bounded-TTL thread-safe cache (minimum 2048-bit RSA modulus, `use: "sig"` only, single cache refresh on unknown `kid`, `http`/`https` scheme validation, no redirects, 256 KiB response cap), plus optional `OPENPAY_JWT_ISSUER` and `OPENPAY_JWT_AUDIENCE`.
- JWT verification invariants:
  - Header `alg` is strictly pinned to the configured mode (`"HS256"` only when `OPENPAY_JWT_SECRET` is set; `"RS256"` only when a JWKS source is configured). `"none"`, missing `alg`, unsupported algorithms, and HMAC-vs-RSA confusion attacks are rejected with `401 Unauthorized`.
  - Signatures are verified (`MessageDigest.isEqual` for HMAC-SHA256; `SHA256withRSA` for RSA) before trusting any payload claims.
  - Numeric `exp` is required; `nbf` (when present), configured `iss`, and configured `aud` (string or array) are strictly validated (`401 Unauthorized` on failure).
  - Space-delimited `scope` claim must contain `ledger:admin` (`403 Forbidden` when missing).
  - Raw tokens, secrets, signing keys, and decoded claims are never included in error messages or logs.
  - If JWKS is unavailable when the cache is cold or expired, verification fails closed with `503 Service Unavailable`.
- When `OPENPAY_ADMIN_API_KEY`, `OPENPAY_JWT_SECRET`, and `OPENPAY_JWT_JWKS_URL` are all unset, the backend **fails closed** and returns `503 Service Unavailable` unless `OPENPAY_ALLOW_INSECURE_ADMIN=true` is explicitly configured for local development.
- Missing credentials return `401 Unauthorized`; invalid `X-Admin-Api-Key` returns `403 Forbidden` (even if a Bearer token is also present, avoiding ambiguous fallback).
- Audit actor attribution: API-key calls record `admin:api-key` (or `admin:api-key:<sanitized>` from optional `X-Admin-Actor`); JWT calls record `admin:jwt:<sanitized-sub>` (falling back to `admin:jwt` when `sub` is absent; client-supplied `X-Admin-Actor` never overrides the signed `sub` claim). Values are sanitized to `[A-Za-z0-9._:@-]` and capped at 64 characters.
- `GET /api/v1/payments/{id}` returns only a safe operational summary (`id`, `accountId`, `type`, `amountCents`, `status`, `counterparty`, `createdAt`) and omits internal fields such as `idempotencyKey`.
- `GET /api/v1/audit` is bounded (`limit` `1..200`, default `50`) and strictly validates optional exact-match `actor` / `action` filters against duplicate, blank, oversized, or disallowed characters (`400 Bad Request`).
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
- Structured access logs record only `requestId`, `method`, `path` (control characters sanitized, no query string), `status`, and `durationMs`. Authentication headers (`X-Admin-Api-Key`, `Authorization`) and request/response bodies are never logged.

### Per-Client Token-Bucket Rate Limiting
- All `/api/v1/*` routes are protected by an in-memory, thread-safe token-bucket rate limiter (`security/RateLimiter.kt`), strictly excluding `/health/live`, `/health/ready`, and `/metrics` so probes and scraping never throttle.
- Configured via `OPENPAY_RATE_LIMIT_RPS` (default `100`) and `OPENPAY_RATE_LIMIT_BURST` (default `200`); setting either to `<= 0` disables rate limiting.
- Buckets are keyed by the sanitized direct peer address (`call.request.local.remoteAddress`, bounded to 64 chars, fallback `"unknown"` — spoofable forwarding headers are not trusted) inside a bounded map (`DEFAULT_MAX_BUCKETS = 10_000`) with stale pruning and LRU eviction to prevent unbounded memory growth.
- Allowed responses include `X-RateLimit-Limit` and `X-RateLimit-Remaining`. Exhausted clients receive `429 Too Many Requests` (`{"error":"Rate limit exceeded"}`) with `Retry-After`, `X-RateLimit-Limit`, and `X-RateLimit-Remaining: 0`, and increment `openpay_rate_limit_rejected_total`.

### LGPD & Data Protection (PII Handling)

This repository uses fictional seed data only and is designed to support **LGPD** (Brazil's Law No. 13.709/2018) data-protection principles in production deployments:

- **Personal data inventory:**
  - `accounts.owner_name` and `accounts.email` — direct personal identifiers on account records.
  - `audit_events.actor` — sanitized operator identifier (`admin:api-key:...` or `admin:jwt:<sub-claim>`) retained for accountability and security auditing.
  - `transactions.counterparty` and `outbox_events.payload` — transactional metadata that may reference merchants or payment descriptors.
- **Data minimization & log hygiene:** Structured access logs, Prometheus metrics, and API error messages exclude names, emails, bearer tokens, API keys, raw headers, and request/response bodies. Operational endpoints minimize exposure: `GET /api/v1/payments/{id}` omits `idempotencyKey`, and `GET /api/v1/admin/outbox` omits raw event `payload` values and truncates `lastError` to 500 characters.
- **Append-only ledger vs. erasure rights (LGPD Art. 16 & Art. 18):** Financial integrity tables (`journal_entries` and `ledger_lines`) store **no** names or emails — only UUID `account_id`, direction (`DEBIT`/`CREDIT`), integer `amount_cents`, and timestamps. In a production deployment, immutable ledger entries are retained under legal/regulatory financial-recordkeeping obligations, while data-subject erasure or anonymization requests target mutable profile fields (`accounts.owner_name`, `accounts.email`) and retention-governed outbox payloads without mutating double-entry history. *Note: an automated self-service anonymization/erasure API endpoint is not yet implemented in this reference repository.*
- **Access control & transport/storage security:** All administrative reads and mutations require fail-closed authentication (`X-Admin-Api-Key` or `HS256`/`RS256` Bearer JWT with `ledger:admin`) and write sanitized audit records. Deployments must terminate TLS at the ingress/gateway (including for `OPENPAY_JWT_JWKS_URL` and webhook targets), enable encryption at rest on PostgreSQL/backups, restrict `/metrics` via `NetworkPolicy` or ingress rules, and manage all credentials via Kubernetes `Secret`s or an external secrets manager rather than committing them to source control.
- **Kubernetes baseline hardening:** Manifests under `k8s/` enforce `runAsNonRoot: true`, `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `capabilities.drop: ["ALL"]`, `seccompProfile: RuntimeDefault`, `automountServiceAccountToken: false`, and scoped `NetworkPolicy` ingress/egress rules.

## Reporting a Vulnerability

Do **not** open a public issue containing exploit details, credentials, or sensitive payloads.

Please report suspected vulnerabilities privately through GitHub Security Advisories for this repository (Security tab → "Report a vulnerability"). Include:
- Affected module or endpoint
- Steps to reproduce or minimal proof of concept
- Impact assessment and suggested remediation (if available)

A response will be provided on a best-effort basis via the private advisory thread.
