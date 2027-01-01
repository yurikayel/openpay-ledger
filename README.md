# OpenPay Ledger

[![CI](https://github.com/yurikayel/openpay-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/yurikayel/openpay-ledger/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

Transactional digital wallet and **double-entry ledger** monorepo showcasing **JVM/Kotlin backend engineering** (ACID conditional debits, append-only double-entry bookkeeping, compensating refunds, `FOR UPDATE SKIP LOCKED` outbox worker, HMAC-SHA256 webhooks, OpenAPI 3.1 contract checks, and real **PostgreSQL 16** CI) paired with **KMP Compose** clients (`android`, `desktop`, `wasmJs` with `roomMain` isolation), **kotlin-inject**, **Room**, and an **Angular** admin backoffice.

Fictional domain demonstrating modular client-server architecture, transactional outbox, and idempotent payment processing.

## Live Preview

Real screenshots captured against the live Ktor backend (H2 mode, ephemeral demo key cleared after login) and Angular Admin backoffice with fictional demo accounts, a real compensating refund (`PAYMENT_REFUNDED`), balanced double-entry reconciliation, outbox DLQ states with an unclipped `Replay` action, a warm BFF Account Overview (`X-Cache: HIT`, `COMPLETE`), and sanitized audit actors:

![OpenPay Admin full overview: admin session, balanced reconciliation, refunded payment lookup, unclipped outbox DLQ table with Replay action, BFF Account Overview (X-Cache: HIT, COMPLETE), accounts, and audit log](./docs/assets/admin-overview.png)
*Full Angular Admin overview running against the local Ktor API (`BALANCED` reconciliation across 4 checked accounts, `REFUNDED` payment lookup, `PENDING`/`FAILED`/`SENT`/`DEAD_LETTER` outbox rows with unclipped `Replay`, live **BFF Account Overview** with `X-Cache: HIT` and `COMPLETE` after an initial `MISS`, active and blocked fictional accounts, and sanitized audit trail).*

![OpenPay Admin payment lookup, compensating refund state, and outbox DLQ table with unclipped Replay button and offset pagination bar](./docs/assets/admin-refund-and-outbox.png)
*Close-up of the Payment Lookup & Refund panel (`REFUNDED` status preventing double-refunds) and the Outbox & DLQ inspection table with compact timestamps, unclipped `Replay` button under `Action`, and the bounded offset pagination bar (`Showing 1–6`, `Previous` / `Next`).*

## Architecture

Full diagram, backend internals, security model, and endpoint matrix: [docs/architecture.md](./docs/architecture.md)

```mermaid
flowchart LR
  subgraph clients [Clients]
    Android[androidApp]
    Desktop[desktopApp]
    Web[webApp Wasm]
    Admin[admin Angular]
  end
  subgraph kmp [shared KMP]
    UI[Compose UI]
    VM[ViewModels]
    Domain[Domain]
  end
  subgraph data [Data]
    Room[(Room SQLite)]
    KtorC[Ktor Client]
  end
  API[Ktor Server]
  Worker[OutboxWorker]
  PG[(PostgreSQL 16)]
  WH[Webhook Receiver]
  Android --> kmp
  Desktop --> kmp
  Web --> kmp
  Admin --> API
  kmp --> Room
  kmp --> KtorC
  KtorC --> API
  API --> PG
  Worker --> PG
  Worker -->|HMAC-SHA256| WH
```

## Modules

| Path | Role |
|------|------|
| `backend/` | Ktor JVM API + Exposed + double-entry ledger + PostgreSQL 16 + outbox worker |
| `shared/` | KMP: domain, data, Compose UI, DI graph |
| `androidApp/` | Android launcher |
| `desktopApp/` | JVM desktop launcher |
| `webApp/` | Wasm browser launcher |
| `admin/` | Angular backoffice (accounts, audit) |

## Backend JVM/Kotlin Highlights

- **ACID Double-Entry Bookkeeping & Compensating Refunds:** Every payment (`pay`), credit/adjustment (`credit`), and idempotent compensating refund (`POST /api/v1/payments/{id}/refund`) writes an immutable, append-only `journal_entries` row and balanced `ledger_lines` (`DEBIT`/`CREDIT`, `amount_cents > 0`) in the **same** database transaction, enforcing `SUM(debit) == SUM(credit)` in application code (`UnbalancedJournalException`) and blocking `UPDATE`/`DELETE` via PostgreSQL triggers. Refunds atomically transition `COMPLETED -> REFUNDED`, reverse balances (`DEBIT merchant-clearing`, `CREDIT account`), and emit `PAYMENT_REFUNDED` outbox and audit events.
- **Atomic Conditional Debit & Idempotency:** Conditional `UPDATE accounts SET balance = balance - ? WHERE id = ? AND status = 'ACTIVE' AND balance >= ?` prevents overdrafts and lost updates under concurrent contention. `Idempotency-Key` enforces payload consistency (`409 Conflict` on mismatch) and resolves `SQLState 23505` races cleanly.
- **Transactional Outbox with `FOR UPDATE SKIP LOCKED`:** `OutboxRepository.fetchPending` and `claimPending` use PostgreSQL `FOR UPDATE SKIP LOCKED` with lease expiration (`OUTBOX_LEASE_SECONDS`) for safe multi-replica claiming, while falling back cleanly to Exposed DSL on H2 for zero-Docker local tests.
- **Wired `WebhookDispatcher` & HMAC-SHA256:** `OutboxWorker` runs optionally in `Application.kt` when `OUTBOX_WORKER_ENABLED=true` (default `false`), delivering signed webhooks via `KtorWebhookTransport` (`X-OpenPay-Signature: sha256=<hex>`, constant-time verification via `MessageDigest.isEqual`), deterministic exponential backoff, DLQ transitions, and graceful shutdown on `ApplicationStopped`.
- **Real Readiness/Liveness Probes, Observability & Contract Sync:** `GET /health/live` returns `200` when the Netty event loop is alive; `GET /health` and `GET /health/ready` execute `SELECT 1` and return `503` when the database is unavailable. `GET /metrics` exposes Micrometer + Prometheus metrics (`openpay_payments_total`, `openpay_refunds_total`, `openpay_credits_total`, `openpay_outbox_pending`, `openpay_outbox_dlq`, `openpay_outbox_replayed_total`, `openpay_rate_limit_rejected_total`). REST contracts and error responses (`400`/`401`/`403`/`404`/`409`/`503`) are formally specified in [docs/openapi.yaml](./docs/openapi.yaml) and verified across `17` routes by `scripts/check_contracts.py` in CI.
- **Per-Client Token-Bucket Rate Limiter (`security/RateLimiter.kt`):** Thread-safe `TokenBucketRateLimiter` guards `/api/v1/*` (exempting `/health/live`, `/health/ready`, and `/metrics`), returning `429 Too Many Requests` (`{"error":"Rate limit exceeded"}`) with `Retry-After`, `X-RateLimit-Limit`, and `X-RateLimit-Remaining: 0`, and incrementing `openpay_rate_limit_rejected_total`. Configured via `OPENPAY_RATE_LIMIT_RPS` (default `100`) and `OPENPAY_RATE_LIMIT_BURST` (default `200`) with bounded memory (`10_000` buckets, stale pruning + LRU eviction).
- **BFF Aggregation, Circuit Breaker & Distributed Redis 7 Cache:** `GET /api/v1/bff/accounts/{id}/overview` (`bff/AccountOverviewBff.kt`) composes account balance, statement, ledger totals, and outbox counts behind a lightweight `CircuitBreaker` (`resilience/CircuitBreaker.kt`) and pluggable TTL `ResponseCache` (`cache/ResponseCache.kt`). Local zero-Docker runs default to `InMemoryTtlCache`; setting `REDIS_URL` enables fail-open `RedisResponseCache` (`cache/RedisResponseCache.kt`, Lettuce + `PSETEX`/`DEL`, `200 ms` timeout, `openpay_bff_cache_errors_total`), surfacing `X-Cache` (`HIT`/`MISS`/`BYPASS`) and `Cache-Control` headers with graceful partial degradation.
- **Dual Admin Auth (`API_KEY_OR_JWT` with HS256 & OIDC RS256/JWKS) & On-Call Runbook:** Administrative routes accept either `X-Admin-Api-Key` or an `Authorization: Bearer <jwt>` requiring `scope: ledger:admin` — supporting both HS256 (`OPENPAY_JWT_SECRET`) and OIDC RS256 via a cached JWKS endpoint (`OPENPAY_JWT_JWKS_URL`, `security/JwksKeyCache.kt`, pure-JDK verification with strict algorithm pinning). Paired with incident triage and recovery procedures in [docs/ONCALL_PLAYBOOK.md](./docs/ONCALL_PLAYBOOK.md) and LGPD/PII controls in [SECURITY.md](./SECURITY.md).
- **Kubernetes Manifests (`k8s/`) & `kubeconform` CI:** Production-baseline manifests (`namespace.yaml`, `configmap.yaml`, `deployment.yaml` non-root with `readOnlyRootFilesystem: true`, `/health/live` & `/health/ready` probes, resource requests/limits, `service.yaml`, `hpa.yaml`, `pdb.yaml`, `networkpolicy.yaml`) validated strictly in CI with `kubeconform -strict -summary k8s/`.
- **Flyway Versioned Migrations & Real PostgreSQL 16 + Redis 7 CI:** `DatabaseFactory` runs Flyway (`V1__baseline.sql`, `V2__double_entry.sql`, `V3__compensating_refunds.sql`) automatically on PostgreSQL startup while keeping zero-Docker H2 `SchemaUtils.create` for local tests. The backend test suite runs on **JUnit 5** (`useJUnitPlatform()`) with **MockK** unit tests (`BffAndWebhookMockKTest`) and a Docker-gated **Testcontainers PostgreSQL 16** test (`TestcontainersPostgresIntegrationTest`, `postgres:16-alpine`). The `backend-postgres` GitHub Actions job validates the full backend suite (including Flyway history, append-only trigger immutability, `FOR UPDATE SKIP LOCKED` claiming, and live `RedisResponseCache` integration) against live `postgres:16` and `redis:7-alpine` service containers.

## KMP 3-Target Build Matrix

Room and `BundledSQLiteDriver` are isolated into the shared `roomMain` hierarchy source set (`android` + `desktop`) so `wasmJs` compiles cleanly without Android/JVM SQLite dependencies.

| Target | Module | Local Store | CI Verification |
| --- | --- | --- | --- |
| Android (`android`) | `shared` + `androidApp` | `RoomLocalStore` (`roomMain`, `offline_queue_snapshots`, `MIGRATION_1_2`) | `:shared:compileDebugKotlinAndroid`, `:androidApp:assembleDebug` |
| Desktop JVM (`desktop`) | `shared` + `desktopApp` | `RoomLocalStore` (`roomMain`, `BundledSQLiteDriver`, `MIGRATION_1_2`) | `:shared:compileKotlinDesktop`, `:shared:desktopTest` |
| Web Wasm (`wasmJs`) | `shared` + `webApp` | `MemoryLocalStore` fallback (in-memory, remote-only MVP) | `:shared:compileKotlinWasmJs`, `:webApp:compileKotlinWasmJs` |

## Current Test Suite

| Module | Command | Tests | Notes |
| --- | --- | --- | --- |
| `backend/` | `./gradlew :backend:test` | **132** tests (27 suites) | JUnit 5 + MockK + Testcontainers: 129 run zero-Docker (123 H2 + 6 MockK) + 2 env-gated live tests (`FlywayMigrationTest` PG 16, `RedisResponseCacheTest` Redis 7) + 1 Docker-gated Testcontainers test (`TestcontainersPostgresIntegrationTest` — all 132 run in `backend-postgres` CI) |
| `shared/` | `./gradlew :shared:desktopTest` | **31** tests (4 suites) | 29 in `commonTest` (`OfflinePaymentQueueTest`, `PaymentRepositoryImplTest`, `HomeViewModelTest`) + 2 in `desktopTest` (`RoomMigrationAndPersistenceTest`) |
| `admin/` | `cd admin && npm test` | **32** tests (12 suites) | `AdminApiKeyStore`, URL/header builders, `OutboxController`, `RefundController`, `BffController`, audit/error helpers |
| Contracts | `python3 scripts/check_contracts.py` | **17** routes | Enforces parity across `Routes.kt`, `openapi.yaml`, `public-api-contract.md`, `architecture.md`, and `k6_ledger.js` |

**Total:** **195** automated tests across **43** suites (**132** backend + **31** shared + **32** admin) and **17** contract-checked REST routes.

## Stack

- **Server:** Kotlin 2.1, JDK 21, Ktor 3 (Server + CIO Client), kotlinx.serialization, Exposed, HikariCP, PostgreSQL 16, Redis 7 (optional via `REDIS_URL`, Lettuce)
- **Clients:** Compose Multiplatform, kotlin-inject, Room (Android + Desktop), Ktor Client
- **Admin:** Angular (standalone components), calls REST API
- **Ops:** Multi-stage `backend/Dockerfile`, Docker Compose (Postgres 16 + Redis 7 + Backend), Kubernetes manifests (`k8s/`), GitHub Actions CI (`build` + `backend-postgres` + `kubeconform`)

## Prerequisites

- **JDK 21** (Gradle + backend)
- **Docker** (for PostgreSQL 16 / full Compose stack; not required for `./gradlew :backend:test` on H2)
- **Android SDK** (for `androidApp`; set `sdk.dir` in `local.properties`)
- **Node.js 20+** (for `admin`)

## Quick start

### Option A: Full stack (PostgreSQL 16 + Redis 7 + Backend) in one command

```bash
docker compose up -d --build
```

Health: http://localhost:8080/health

### Option B: Database only + local Gradle run

```bash
docker compose up -d postgres

# Windows
.\gradlew.bat :backend:run

# macOS / Linux
./gradlew :backend:run
```

### Enable the optional Outbox Webhook Worker

Set the following environment variables (in shell or Docker Compose):

```bash
OUTBOX_WORKER_ENABLED=true
WEBHOOK_TARGET_URL=http://localhost:9000/webhooks/openpay
WEBHOOK_SIGNING_SECRET=your-shared-secret
```

Optional tuning: `OUTBOX_POLL_INTERVAL_MS` (default `5000`), `OUTBOX_BATCH_SIZE` (default `50`), `OUTBOX_LEASE_SECONDS` (default `30`).

### Run tests locally (zero Docker required)

```bash
# Windows
.\gradlew.bat :backend:test :shared:desktopTest :shared:compileKotlinWasmJs :webApp:compileKotlinWasmJs --no-daemon
python scripts/check_contracts.py
cd admin && npm test

# macOS / Linux
./gradlew :backend:test :shared:desktopTest :shared:compileKotlinWasmJs :webApp:compileKotlinWasmJs --no-daemon
python3 scripts/check_contracts.py
cd admin && npm test
```

To run backend tests against PostgreSQL 16 and Redis 7 locally, set `OPENPAY_TEST_JDBC_URL`, `OPENPAY_TEST_JDBC_USER`, `OPENPAY_TEST_JDBC_PASSWORD`, and `OPENPAY_TEST_REDIS_URL` (e.g. `redis://localhost:6379`). When unset, local runs use H2 and `InMemoryTtlCache` by default.

### Clients

- **Android:** `.\gradlew.bat :androidApp:installDebug` (emulator base URL `http://10.0.2.2:8080`)
- **Desktop:** `.\gradlew.bat :desktopApp:run` (`http://localhost:8080`)
- **Web (Wasm):** `.\gradlew.bat :webApp:wasmJsBrowserDevelopmentRun` (`http://localhost:8080`)
- **Admin:** `cd admin && npm install && npm start` (`http://localhost:4200`)

## API Endpoints

Full OpenAPI 3.1 specification: [docs/openapi.yaml](./docs/openapi.yaml)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/health` | Readiness/liveness probe (`SELECT 1`; returns `503` if DB is down) |
| GET | `/health/live` | Kubernetes liveness probe (`200` when Netty event loop is alive) |
| GET | `/health/ready` | Kubernetes readiness probe (`SELECT 1`; returns `503` if DB is down) |
| GET | `/metrics` | Prometheus scrape endpoint (Micrometer + OpenPay business metrics) |
| GET | `/api/v1/accounts` | List accounts (including treasury & merchant clearing) |
| GET | `/api/v1/accounts/{id}` | Account + cached balance |
| GET | `/api/v1/accounts/{id}/statement` | Transaction list (newest first) |
| GET | `/api/v1/accounts/{id}/journal` | Double-entry journal entries + debit/credit totals |
| GET | `/api/v1/bff/accounts/{id}/overview` | Aggregated account overview (`CircuitBreaker` + TTL `ResponseCache`, `X-Cache` header) |
| POST | `/api/v1/payments` | Idempotent debit (`Idempotency-Key` header) |
| GET | `/api/v1/payments/{id}` | Payment summary lookup without `idempotencyKey` (**admin auth required**) |
| POST | `/api/v1/payments/{id}/refund` | Idempotent compensating refund (`Idempotency-Key`, **admin auth required**) |
| PATCH | `/api/v1/accounts/{id}/status` | Block / unblock account (**admin auth required**) |
| GET | `/api/v1/audit` | Audit trail, bounded & filterable (**admin auth required**) |
| GET | `/api/v1/admin/reconcile` | Reconcile cached balances vs. `ledger_lines` (**admin auth required**) |
| GET | `/api/v1/admin/outbox` | Outbox event summaries, bounded & status-filterable (**admin auth required**) |
| POST | `/api/v1/admin/outbox/{id}/replay` | Requeue a `DEAD_LETTER` outbox event to `PENDING` (**admin auth required**) |

Payment errors return JSON `{ "error": "..." }`: **400** for invalid amount (`<= 0`), blank idempotency key, blocked accounts, insufficient funds, or missing accounts; **409 Conflict** when an `Idempotency-Key` is reused with different parameters (or a payment is already refunded / non-refundable); **429 Too Many Requests** with `Retry-After` when throttled by `TokenBucketRateLimiter`; **503** when the database is unavailable.

## Security

Administrative routes (`GET /api/v1/payments/{id}`, `POST /api/v1/payments/{id}/refund`, `GET /api/v1/audit`, `GET /api/v1/admin/reconcile`, `GET /api/v1/admin/outbox`, `POST /api/v1/admin/outbox/{id}/replay`, and `PATCH /api/v1/accounts/{id}/status`) accept **either** `X-Admin-Api-Key` or an OAuth2/OIDC-compatible `Authorization: Bearer <jwt>` (HS256 or RS256/JWKS):

- **Fail-closed default:** When `OPENPAY_ADMIN_API_KEY`, `OPENPAY_JWT_SECRET`, and `OPENPAY_JWT_JWKS_URL` are all unset, the backend logs a warning and rejects administrative requests with **`503 Service Unavailable`** unless `OPENPAY_ALLOW_INSECURE_ADMIN=true` is explicitly set for local development or demos.
- **API key verification:** When `OPENPAY_ADMIN_API_KEY` is configured, missing credentials receive **`401 Unauthorized`**, invalid keys receive **`403 Forbidden`**, and keys are verified using SHA-256 + `MessageDigest.isEqual` to avoid leaking key bytes or length via timing.
- **JWT Bearer verification (`security/JwtAuth.kt` & `security/JwksKeyCache.kt`):** Pure-JDK verifier (zero external dependencies) supporting HS256 (`OPENPAY_JWT_SECRET`) and OIDC RS256 (`OPENPAY_JWT_JWKS_URL`, bounded-TTL cache with single refresh on unknown `kid`), plus optional `OPENPAY_JWT_ISSUER` / `OPENPAY_JWT_AUDIENCE`. Strictly pins `alg` to the configured mode (rejects `alg: "none"` and HMAC-vs-RSA confusion), validates `exp` (required), `nbf`, `iss`, and `aud` (`401`), and requires `ledger:admin` in space-delimited `scope` (`403`).
- **Audit actor attribution:** API-key operations record `admin:api-key` (or `admin:api-key:<sanitized>` from optional `X-Admin-Actor`); JWT operations record `admin:jwt:<sanitized-sub>` (falling back to `admin:jwt` when `sub` is absent; `X-Admin-Actor` never overrides the signed `sub`). Values are stripped to `[A-Za-z0-9._:@-]` and capped at 64 characters. In insecure dev mode, `admin:insecure-dev` is recorded.
- **Docker Compose dev default:** `docker-compose.yml` sets `OPENPAY_ADMIN_API_KEY=dev-only-change-me` (explicit non-secret example) and `OPENPAY_ALLOW_INSECURE_ADMIN=false`. Override `OPENPAY_ADMIN_API_KEY` in any shared or deployed environment.
- **Operational routes:** `/health`, `/metrics`, and read-only wallet endpoints remain accessible without the admin key in this demo configuration; restrict `/metrics` at the ingress/network layer in production.
- **Correlation ID & structured logs:** Every HTTP request validates `X-Request-Id` against `^[A-Za-z0-9._-]{1,64}$` (replacing missing, duplicated, or malformed values with a generated UUID to prevent log injection), echoes it on the response, records structured access logs (`requestId`, `method`, `path`, `status`, `durationMs`) without sensitive headers or payloads, and propagates `requestId` into `payment.completed` and `PAYMENT_REFUNDED` outbox event payloads.

See [SECURITY.md](./SECURITY.md) for the full security policy and vulnerability reporting process.

## Architectural Decisions & Trade-offs

- **Double-entry journal + cached wallet balance:** Each `pay` debits the customer account and credits `merchant-clearing` (`00000000-0000-0000-0000-000000000002`), updating the customer's cached balance conditionally and incrementing the clearing balance with strict lock ordering (`customer -> clearing`) to prevent deadlocks. Each `credit`/adjustment posts `DEBIT treasury` (`00000000-0000-0000-0000-000000000001`) / `CREDIT account`; the treasury position lives authoritatively in `ledger_lines`.
- **Transactional Outbox vs. dual-write:** `PaymentRepository.pay` commits balance update, transaction row, double-entry journal, and `outbox_events` row (`payment.completed`) atomically. Dual-writing directly to webhooks inside the HTTP handler risks phantom events on rollback or lost events on timeouts.
- **`Idempotency-Key` semantics:** Resolved from the non-blank `Idempotency-Key` header (falling back to body `idempotencyKey`). Payment replays must match `(accountId, amountCents, type, counterparty)` and refund replays must match `(paymentId, reason)` or return `409 Conflict`. Concurrent `23505` races roll back cleanly and re-read the winning transaction.
- **HMAC-SHA256 webhooks & Dead-Letter Queue (DLQ):** `HmacSigner` signs webhook payloads as `sha256=<hex>` and verifies with constant-time `MessageDigest.isEqual`. `WebhookDispatcher` claims rows via `claimPending` (`FOR UPDATE SKIP LOCKED` on PostgreSQL + lease window), applies deterministic exponential backoff via `RetryPolicy` (`min(maxDelayMs, baseDelayMs * 2^(attempt - 1))`), and transitions exhausted rows to `DEAD_LETTER`.
- **Offline-first KMP store-and-forward queue:** `OfflinePaymentQueue` in `shared/src/commonMain` is wired into `PaymentRepositoryImpl` and `HomeViewModel`, using pure Kotlin (`kotlinx.serialization` + `kotlinx.datetime`) across Android, Desktop, and Wasm with FIFO ordering, `idempotencyKey` deduplication, exponential backoff, DLQ with manual recovery actions (`Retry DLQ` / `Clear DLQ`, plus per-key discard), and `exportJson()`/`importJson()` snapshots persisted to Room (`offline_queue_snapshots`, `MIGRATION_1_2`) on Android/Desktop and `MemoryLocalStore` on Wasm. Network errors, `5xx`, and `429 Too Many Requests` are treated as transient retryable failures (preserving the original `idempotencyKey` and safely parsing optional `Retry-After` seconds).
- **API contract tracking:** Formal REST spec in [docs/openapi.yaml](./docs/openapi.yaml) plus cross-layer contract notes in [docs/public-api-contract.md](./docs/public-api-contract.md), verified across `17` routes by `scripts/check_contracts.py`.

### Load testing with `k6`

A runnable script is provided at `loadtest/k6_ledger.js` targeting `POST /api/v1/payments` with unique `Idempotency-Key` headers. Real benchmark results have not been collected yet — run it against your own environment to capture baselines:

```bash
k6 run -e BASE_URL=http://localhost:8080 -e ACCOUNT_ID=<uuid> -e VUS=10 -e DURATION=30s loadtest/k6_ledger.js
```

## Migrations & Observability

### Flyway versioned migrations (PostgreSQL 16)

SQL migrations live under `backend/src/main/resources/db/migration/` and run automatically on application startup when `DATABASE_URL` starts with `jdbc:postgresql:`:

- `V1__baseline.sql` — `accounts`, `transactions`, `audit_events`, and `outbox_events` tables plus operational indexes.
- `V2__double_entry.sql` — `journal_entries`, `ledger_lines`, system contra-account seeds (`treasury` and `merchant-clearing`), and `prevent_ledger_mutation()` triggers enforcing append-only immutability.
- `V3__compensating_refunds.sql` — extends `transactions.status` check constraint with `REFUNDED` and `journal_entries.entry_type` check constraint with `REFUND`.

Local H2 tests continue to use Exposed `SchemaUtils.create` so `./gradlew :backend:test` works with zero Docker setup. In CI, `backend-postgres` executes Flyway migrations against a real `postgres:16` container and verifies `flyway_schema_history` and trigger enforcement (`FlywayMigrationTest`).

### Prometheus metrics (`GET /metrics`)

The backend installs Ktor `MicrometerMetrics` backed by `PrometheusMeterRegistry` and exposes `GET /metrics` (`text/plain; version=0.0.4; charset=utf-8`) with standard JVM/HTTP meters plus business metrics:

- `openpay_payments_total{outcome="accepted|idempotent|insufficient_funds|conflict|invalid"}` — payment attempts by outcome.
- `openpay_refunds_total{status="accepted|idempotent|conflict|not_found|invalid"}` — compensating refund attempts by outcome.
- `openpay_credits_total` — accepted account credit operations.
- `openpay_outbox_pending` — live count of `PENDING` and retryable `FAILED` outbox rows.
- `openpay_outbox_dlq` — live count of `DEAD_LETTER` outbox rows.
- `openpay_outbox_replayed_total` — dead-letter outbox events manually replayed via `/api/v1/admin/outbox/{id}/replay`.
- `openpay_bff_cache_errors_total{backend="redis",op="get|put|invalidate"}` — fail-open Redis cache errors.
- `openpay_rate_limit_rejected_total` — requests rejected with `429 Too Many Requests` by `TokenBucketRateLimiter` on `/api/v1/*`.

### Observability-as-Code (`observability/`)

Versioned monitoring assets aligned with `LedgerMetrics.kt` (ready to import into your own Prometheus / Grafana stack; not pre-deployed to any hosted cluster):

- `observability/prometheus-alerts.yml` — Prometheus alert rules for DLQ depth, outbox backlog, BFF degraded sections, Redis cache errors, HTTP `429` rejections, and payment/refund `409` conflict spikes, linked to `docs/ONCALL_PLAYBOOK.md`.
- `observability/grafana-dashboard.json` — Grafana dashboard (`schemaVersion: 39`, `uid: openpay-ledger-overview`) covering all `10` exported `openpay_*` metrics.
- `scripts/check_observability.py` — offline validator enforced in CI that parses both files and guarantees zero drifted/unknown `openpay_*` metric names against `LedgerMetrics.kt`.

## How to verify in 60s

1. **Zero-Docker tests (H2 + KMP + contracts + admin):** run `.\gradlew.bat :backend:test :shared:desktopTest :shared:compileKotlinWasmJs :webApp:compileKotlinWasmJs --no-daemon`, `python scripts/check_contracts.py`, and `cd admin && npm test`.
2. **Start full stack (PostgreSQL 16 + API):** run `docker compose up -d --build` (runs Flyway `V1`–`V3` automatically).
3. **Check readiness, metrics & reconciliation:**
   ```bash
   curl -s http://localhost:8080/health
   curl -s -H "X-Admin-Api-Key: dev-only-change-me" http://localhost:8080/api/v1/admin/reconcile
   curl -s http://localhost:8080/metrics | grep openpay_
   ```
4. **Replay a dead-letter outbox event:** `curl -i -X POST -H "X-Admin-Api-Key: dev-only-change-me" http://localhost:8080/api/v1/admin/outbox/<dead-letter-uuid>/replay` (`200` on replay, `401` if missing key, `403` if invalid key, `404` if missing, `409` if not `DEAD_LETTER`).

## Docs

- [Security Policy](./SECURITY.md)
- [On-Call Playbook](./docs/ONCALL_PLAYBOOK.md)
- [OpenAPI 3.1 Spec](./docs/openapi.yaml)
- [Architecture](./docs/architecture.md)
- [ADR 001 — Offline-first statement](./docs/adr/001-offline-first-statement.md)
- [Public API Contract](./docs/public-api-contract.md)

## License

MIT — see [LICENSE](./LICENSE).
