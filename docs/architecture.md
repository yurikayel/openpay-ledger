# Architecture

OpenPay Ledger is a monorepo combining a **Ktor/JVM double-entry ledger backend** backed by **PostgreSQL 16**, **Kotlin Multiplatform (KMP) Compose** clients, and an **Angular** admin backoffice.

## System Overview

```mermaid
flowchart LR
  subgraph clients [Clients]
    Android["androidApp (Compose + Room)"]
    Desktop["desktopApp (Compose + Room)"]
    Web["webApp (Wasm, remote-only)"]
    Admin["admin (Angular, in-memory X-Admin-Api-Key)"]
  end

  subgraph shared ["shared/ (KMP)"]
    UI["presentation/ (Compose UI, ViewModels)"]
    Domain["domain/ (Models, Repository Interfaces)"]
    Data["data/ (Room DAOs, Ktor Client, OfflinePaymentQueue)"]
    DI["di/ (kotlin-inject)"]
  end

  subgraph backend ["backend/ (Ktor JVM + Exposed)"]
    Pipeline["CallId (X-Request-Id) + CallLogging + MicrometerMetrics + TokenBucketRateLimiter (429) + CORS + StatusPages"]
    Auth["AdminAuth (API key / JWT HS256 & OIDC RS256/JWKS, fail-closed)"]
    Routes["Routes: /health, /health/live, /health/ready, /metrics, /api/v1/*"]
    PayRepo["PaymentRepository (atomic conditional UPDATE + Idempotency-Key)"]
    LedgerRepo["LedgerRepository (append-only double-entry + reconcile)"]
    OutboxRepo["OutboxRepository (FOR UPDATE SKIP LOCKED + lease + bounded pagination)"]
    Bff["AccountOverviewBff (async fan-out + CircuitBreaker + ResponseCache)"]
    Worker["OutboxWorker + WebhookDispatcher + HmacSigner"]
    Metrics["LedgerMetrics (10 openpay_* metrics, Prometheus registry)"]
  end

  subgraph db ["PostgreSQL 16 (Flyway V1/V2/V3) & Redis 7"]
    Core["accounts, transactions, audit_events"]
    Ledger["journal_entries, ledger_lines (prevent_ledger_mutation trigger)"]
    Outbox["outbox_events"]
    Redis["redis:7-alpine (optional REDIS_URL)"]
  end

  WH["Webhook Receiver (X-OpenPay-Signature)"]
  Prom["Prometheus Scraper"]

  Android --> shared
  Desktop --> shared
  Web --> shared
  UI --> Domain
  Data --> Domain
  DI -.-> shared

  Data -->|"HTTP + Idempotency-Key + X-Request-Id"| Pipeline
  Admin -->|"HTTP + X-Admin-Api-Key + X-Admin-Actor"| Pipeline
  Pipeline --> Routes
  Routes --> Auth
  Routes --> Bff
  Routes --> PayRepo
  Routes --> LedgerRepo
  Routes --> OutboxRepo
  Routes --> Metrics
  Bff --> LedgerRepo
  Bff --> OutboxRepo
  Bff --> Metrics
  Bff -.->|"GET / PSETEX / DEL (fail-open)"| Redis
  Prom -->|"GET /metrics"| Routes

  PayRepo --> Core
  PayRepo --> Ledger
  PayRepo --> Outbox
  LedgerRepo --> Ledger
  LedgerRepo --> Core
  OutboxRepo --> Outbox
  Worker --> OutboxRepo
  Worker -->|"POST + HMAC-SHA256"| WH
```

`OfflinePaymentQueue` (`shared/src/commonMain`) is wired into `PaymentRepositoryImpl`, persisting JSON snapshots via `LocalStore` (Room `offline_queue_snapshots` table on Android/Desktop, in-memory fallback on Wasm). Transient network, `5xx`, and `429 Too Many Requests` payment failures (parsing optional `Retry-After` seconds on `HttpStatusException`) enqueue with the exact `idempotencyKey` (non-429 deterministic `4xx` client errors are never enqueued), and `flushPending()` / `retryDue()` replay due items with exponential backoff, dead-letter exhaustion, manual recovery (`retryDeadLetters()` / `discardDeadLetter()`), and already-accepted deduplication.

## KMP Shared Layers (`shared/`)

```text
presentation/   Compose screens, ViewModels, UiState
domain/         Pure Kotlin models and repository interfaces
data/           Room DAOs, Ktor Client API, repositories, OfflinePaymentQueue
di/             kotlin-inject components (expect/actual engines)
```

**Dependency rule:** `presentation -> domain <- data`. `domain` has zero Android/Compose imports.

| Target | Room | Notes |
| --- | --- | --- |
| Android (`androidApp/`) | Yes | Primary mobile client (`http://10.0.2.2:8080` in emulator) |
| Desktop JVM (`desktopApp/`) | Yes | Same Room schema as Android |
| Wasm Web (`webApp/`) | No (MVP) | Remote-only client |

## Backend Design (`backend/`)

### Request Pipeline & Observability

- **Correlation ID (`RequestId` in `RequestContext.kt`):** Ktor `CallId` validates incoming `X-Request-Id` against `^[A-Za-z0-9._-]{1,64}$`. Missing, duplicate, oversized, or malformed values are replaced with a generated UUID, echoed on the response header, attached to MDC (`requestId`), and propagated into `payment.completed` outbox event payloads.
- **Structured Access Logs:** Ktor `CallLogging` emits `requestId=<id> method=<method> path=<path> status=<status> durationMs=<ms>` with control characters sanitized and without query strings, auth headers, or request/response bodies.
- **Rate Limiting (`security/RateLimiter.kt`):** Thread-safe `TokenBucketRateLimiter` guards `/api/v1/*` (exempting `/health`, `/health/live`, `/health/ready`, and `/metrics`), returning `429 Too Many Requests` (`{"error":"Rate limit exceeded"}`) with `Retry-After`, `X-RateLimit-Limit`, and `X-RateLimit-Remaining: 0`, and incrementing `openpay_rate_limit_rejected_total`. Configured via `OPENPAY_RATE_LIMIT_RPS` (default `100`) and `OPENPAY_RATE_LIMIT_BURST` (default `200`) with bounded memory (`10_000` buckets, stale pruning + LRU eviction).
- **Health Probes (`GET /health`, `/health/live`, `/health/ready`):** `/health` and `/health/ready` execute `SELECT 1` and return `200` (`{"status":"ok","database":"up"}`) or `503` (`{"status":"degraded","database":"down"}`); `/health/live` returns `200` (`{"status":"ok"}`) without hitting the database for Kubernetes liveness probing.
- **Metrics (`GET /metrics`):** Ktor `MicrometerMetrics` backed by `PrometheusMeterRegistry` exposes JVM/HTTP metrics plus all **10** OpenPay business metrics (`LedgerMetrics`):
  - `openpay_payments_total{outcome="accepted|idempotent|insufficient_funds|conflict|invalid"}`
  - `openpay_refunds_total{status="accepted|idempotent|conflict|not_found|invalid"}`
  - `openpay_credits_total`
  - `openpay_outbox_pending`
  - `openpay_outbox_dlq`
  - `openpay_outbox_replayed_total`
  - `openpay_bff_requests_total{cache="hit|miss",partial="true|false"}`
  - `openpay_bff_degraded_sections_total{section="statement|journal|outbox"}`
  - `openpay_bff_cache_errors_total{backend="redis",op="get|put|invalidate"}`
  - `openpay_rate_limit_rejected_total`
- **Observability-as-Code (`observability/`):** `prometheus-alerts.yml` and `grafana-dashboard.json` (`schemaVersion: 39`, `uid: openpay-ledger-overview`) cover `10/10` exported `openpay_*` metrics and are verified offline against `LedgerMetrics.kt` by `scripts/check_observability.py` in CI.

### BFF Aggregation, Resilience & Cache Seam

- **Parallel Fan-Out (`AccountOverviewBff`):** `GET /api/v1/bff/accounts/{id}/overview` first validates the critical account lookup (`404` if missing, avoiding wasted queries on unknown IDs) and then fetches recent transactions, ledger debit/credit totals, and account outbox event counts concurrently via `coroutineScope { async { ... } }` on `Dispatchers.IO`.
- **Timeout & Circuit Breaker (`resilience/CircuitBreaker.kt`):** Each non-critical section executes under a per-section `withTimeout` (`1_500 ms` default) inside a coroutine-safe (`Mutex`) `CircuitBreaker` (`CLOSED -> OPEN -> HALF_OPEN -> CLOSED`, injected `clock` for deterministic tests). Timeouts count as downstream failures while external coroutine cancellations release in-flight `HALF_OPEN` probes without tripping the breaker. Failing or open sections degrade gracefully to `200 OK` with `partial = true` and `degradedSections` instead of cascading `500`.
- **Pluggable Cache (`cache/ResponseCache.kt`, `cache/RedisResponseCache.kt`):** The BFF depends on the async-friendly `ResponseCache` interface (`get` / `put` / `invalidate`, cache key `bff:overview:{id}:{limit}`, `5_000 ms` TTL). When `REDIS_URL` is unset/blank, the backend defaults to the bounded **`InMemoryTtlCache`** (per-instance LRU eviction + TTL + injected `clock`, zero external Redis required for local H2 runs). When `REDIS_URL` is set (as in Docker Compose with `redis:7-alpine`), `Application.kt` wires **`RedisResponseCache`** (Lettuce `6.5.x` async client, Netty `4.1.118.Final` aligned via `netty-bom`, JSON envelope via `kotlinx.serialization`, `PSETEX` TTL, `DEL` invalidation, `200 ms` command timeout, `DisconnectedBehavior.REJECT_COMMANDS`, and clean `AutoCloseable.close()` on `ApplicationStopping`). Any unreachable host, timeout, or malformed JSON fails open (logs concise warning without credentials, increments `openpay_bff_cache_errors_total`, returns `null` / ignores writes) so the BFF continues serving `200 OK` from PostgreSQL. Partial (`partial = true`) responses are never stored in cache and return `Cache-Control: no-store`.

### Security (`AdminAuth.kt`, `JwtAuth.kt` & `JwksKeyCache.kt`)

- Protected routes: `GET /api/v1/payments/{id}`, `POST /api/v1/payments/{id}/refund`, `PATCH /api/v1/accounts/{id}/status`, `GET /api/v1/audit`, `GET /api/v1/admin/reconcile`, `GET /api/v1/admin/outbox`, and `POST /api/v1/admin/outbox/{id}/replay`.
- **Dual auth (API Key or JWT Bearer HS256/RS256):** Accepts either `X-Admin-Api-Key` (SHA-256 + `MessageDigest.isEqual` constant-time verification against `OPENPAY_ADMIN_API_KEY`) **or** `Authorization: Bearer <jwt>` verified by pure-JDK `JwtAuth.kt` + `JwksKeyCache.kt` using either HS256 (`OPENPAY_JWT_SECRET`) or OIDC RS256 via cached JWKS (`OPENPAY_JWT_JWKS_URL`, bounded TTL, single refresh on unknown `kid`), plus optional `OPENPAY_JWT_ISSUER` and `OPENPAY_JWT_AUDIENCE`. Zero external dependencies required.
- **JWT pinning & claims:** Header `alg` is strictly pinned to the configured mode (`HS256` only when `OPENPAY_JWT_SECRET` is set; `RS256` only when a JWKS source is configured), rejecting `"none"`, missing `alg`, and HMAC-vs-RSA confusion; signatures are verified before trusting claims; numeric `exp` is required; `nbf`, `iss`, and `aud` (string or array) are validated (`401`); missing `ledger:admin` in space-delimited `scope` returns `403`.
- **Fail-closed default:** If `OPENPAY_ADMIN_API_KEY`, `OPENPAY_JWT_SECRET`, and `OPENPAY_JWT_JWKS_URL` are all unset, admin requests return `503 Service Unavailable` unless `OPENPAY_ALLOW_INSECURE_ADMIN=true` is explicitly enabled for local development.
- **Audit actor attribution:** API-key requests record `admin:api-key` (or `admin:api-key:<sanitized>` from optional `X-Admin-Actor`); JWT requests record `admin:jwt:<sanitized-sub>` (falling back to `admin:jwt` when `sub` is absent; `X-Admin-Actor` never overrides the signed `sub` claim). Sanitized to `[A-Za-z0-9._:@-]` and capped at 64 characters.
- **CORS:** Restricted to `localhost` and `127.0.0.1` development ports; exposes `X-Request-Id` and `X-Cache`, and allows `Authorization`, `Idempotency-Key`, `X-Admin-Api-Key`, `X-Admin-Actor`, and `X-Request-Id`.

### Transactional Payment & Double-Entry Ledger

- **Atomic conditional debit (`PaymentRepository.debitAccount`):** Executes `UPDATE accounts SET balance = balance - ? WHERE id = ? AND status = 'ACTIVE' AND balance >= ?`, preventing overdrafts, lost updates, and debits against blocked accounts under contention.
- **Idempotency:** Non-blank `Idempotency-Key` header takes precedence over body `idempotencyKey`. Replays must match `(accountId, amountCents, type)` or fail with `409 Conflict` (`IdempotencyConflictException`); concurrent unique-key (`23505`) races roll back and return the winning transaction.
- **Single ACID transaction:** `PaymentRepository.pay` commits the balance debit, `transactions` row, `merchant-clearing` balance increment (`00000000-0000-0000-0000-000000000002`), balanced `journal_entries`/`ledger_lines`, and `outbox_events` (`payment.completed`) atomically.
- **Append-only bookkeeping (`LedgerRepository`):** Enforces `lines.size >= 2`, `amount_cents > 0`, and `SUM(DEBIT) == SUM(CREDIT)` (`UnbalancedJournalException`). `credit` posts `DEBIT treasury` (`00000000-0000-0000-0000-000000000001`) / `CREDIT account`; treasury's net issued position lives authoritatively in `ledger_lines`.
- **PostgreSQL immutability trigger:** `V2__double_entry.sql` defines `prevent_ledger_mutation()` and attaches `BEFORE UPDATE OR DELETE` triggers (`trg_journal_entries_immutable`, `trg_ledger_lines_immutable`) to `journal_entries` and `ledger_lines`.

### Transactional Outbox & Webhook Delivery

- **Multi-worker claiming (`OutboxRepository.claimPending`):** Uses PostgreSQL `FOR UPDATE SKIP LOCKED` and advances `next_attempt_at` by `OUTBOX_LEASE_SECONDS` (default `30`) to prevent duplicate dispatch across replicas; falls back to Exposed DSL on H2 for zero-Docker local tests.
- **Signing & transport (`HmacSigner`, `KtorWebhookTransport`):** Signs raw JSON payloads with HMAC-SHA256 (`X-OpenPay-Signature: sha256=<hex>`) and attaches `X-OpenPay-Event-Id` and `X-OpenPay-Event-Type`. Verification uses constant-time `MessageDigest.isEqual`.
- **Backoff & DLQ (`RetryPolicy`, `WebhookDispatcher`):** Applies deterministic exponential backoff (`min(maxDelayMs, baseDelayMs * 2^(attempt - 1))`) and transitions exhausted rows to `DEAD_LETTER`.
- **Worker lifecycle (`OutboxWorker`):** Optional background coroutine wired in `Application.kt` when `OUTBOX_WORKER_ENABLED=true` (default `false`); stopped cleanly on `ApplicationStopped`.

### Database Migrations (`DatabaseFactory.kt`)

- On PostgreSQL (`DATABASE_URL` starting with `jdbc:postgresql:`), Flyway runs automatically at startup:
  - `V1__baseline.sql` — `accounts`, `transactions`, `audit_events`, `outbox_events`, and operational indexes.
  - `V2__double_entry.sql` — `journal_entries`, `ledger_lines`, `prevent_ledger_mutation()` triggers, and system contra-account seeds (`treasury` and `merchant-clearing`).
  - `V3__compensating_refunds.sql` — extends `transactions.status` check constraint with `REFUNDED` and `journal_entries.entry_type` check constraint with `REFUND`.
- H2 tests use Exposed `SchemaUtils.create` so `./gradlew :backend:test` runs with zero Docker setup. `backend/src/main/resources/db/init.sql` also exists as a combined schema + demo seed script.

## Admin Backoffice (`admin/`)

- Standalone Angular components communicating over `HttpClient` with REST endpoints (`/api/v1/accounts`, `/api/v1/accounts/{id}/status`, `/api/v1/payments/{id}`, `/api/v1/payments/{id}/refund`, `/api/v1/audit`, `/api/v1/admin/reconcile`, `/api/v1/admin/outbox`, `/api/v1/admin/outbox/{id}/replay`).
- `AdminApiKeyStore` (`admin/src/app/admin-client.ts`) holds `X-Admin-Api-Key` strictly **in memory** for the current tab session and never writes it to `localStorage`, `sessionStorage`, or cookies.

## Deployment & Verification Baseline

- **Kubernetes (`k8s/`):** Production-baseline manifests (`namespace.yaml`, `configmap.yaml`, `deployment.yaml`, `service.yaml`, `hpa.yaml`, `pdb.yaml`, `networkpolicy.yaml`) configured with non-root runtime, `readOnlyRootFilesystem: true`, `/health/live` and `/health/ready` probes, and resource requests/limits; validated strictly in CI via `kubeconform -strict -summary k8s/`.
- **CI Gates (`.github/workflows/ci.yml`):** Three jobs — `build` (backend H2/MockK tests, KMP Desktop/Android/WasmJs builds + `:shared:desktopTest`, Android debug APK, `scripts/check_contracts.py`, `scripts/check_observability.py`, `node --check loadtest/k6_ledger.js`, Angular typecheck/test/build), `backend-postgres` (full backend JUnit 5 suite against live `postgres:16` and `redis:7-alpine` service containers), and `kubeconform`.
- **Verified Counts:** **187** automated tests across **40** suites (`126` backend across `24` suites, `31` shared across `4` suites, `30` admin across `12` suites), **17** OpenAPI `3.1.0` contract-checked REST routes, and `10/10` observability metric parity.

## REST Endpoints Summary

Formal contract: [openapi.yaml](./openapi.yaml) (OpenAPI `3.1.0`, `17` routes — verified together with `docs/public-api-contract.md`, this table, and `loadtest/k6_ledger.js` against `Routes.kt` by `scripts/check_contracts.py` in CI).

| Method | Path | Auth | Purpose |
| --- | --- | --- | --- |
| `GET` | `/health` | Public | DB readiness probe (`200` / `503`) |
| `GET` | `/health/live` | Public | Kubernetes liveness probe (`200` when event loop is alive) |
| `GET` | `/health/ready` | Public | Kubernetes DB readiness probe (`200` / `503`) |
| `GET` | `/metrics` | Public* | Prometheus text exposition metrics |
| `GET` | `/api/v1/bff/accounts/{id}/overview` | Public | Parallel BFF overview (`limit` `1..50`, default `10`) with per-section timeout, circuit breaker fallback, and pluggable TTL cache (`InMemoryTtlCache` default; `RedisResponseCache` when `REDIS_URL` is set) |
| `GET` | `/api/v1/accounts` | Public | List accounts (incl. system contra-accounts) |
| `GET` | `/api/v1/accounts/{id}` | Public | Account details and cached balance |
| `GET` | `/api/v1/accounts/{id}/statement` | Public | Account transactions (newest first, bounded `limit`/`offset`, `created_at DESC, id DESC`, `404` unknown) |
| `GET` | `/api/v1/accounts/{id}/journal` | Public | Double-entry journal entries (bounded `limit`/`offset`, `created_at DESC, id DESC`) and full-account totals |
| `POST` | `/api/v1/payments` | Public | Atomic idempotent debit (`Idempotency-Key`, `X-Request-Id`) |
| `GET` | `/api/v1/payments/{id}` | `X-Admin-Api-Key` / Bearer JWT | Payment summary lookup (no `idempotencyKey`) |
| `POST` | `/api/v1/payments/{id}/refund` | `X-Admin-Api-Key` / Bearer JWT | Atomic idempotent compensating refund (audited, `PAYMENT_REFUNDED` outbox) |
| `GET` | `/api/v1/audit` | `X-Admin-Api-Key` / Bearer JWT | Audit trail (newest first, bounded & filterable) |
| `PATCH` | `/api/v1/accounts/{id}/status` | `X-Admin-Api-Key` / Bearer JWT | Block/unblock account (audited) |
| `GET` | `/api/v1/admin/reconcile` | `X-Admin-Api-Key` / Bearer JWT | Reconcile cached balances vs. `ledger_lines` |
| `GET` | `/api/v1/admin/outbox` | `X-Admin-Api-Key` / Bearer JWT | Outbox event summaries (bounded & status-filterable) |
| `POST` | `/api/v1/admin/outbox/{id}/replay` | `X-Admin-Api-Key` / Bearer JWT | Requeue `DEAD_LETTER` event to `PENDING` (audited) |

\* Restrict `/metrics` at the ingress/network layer in production deployments.
