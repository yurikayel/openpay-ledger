# OpenPay Ledger

[![CI](https://github.com/yurikayel/openpay-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/yurikayel/openpay-ledger/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

> **Note:** Transactional account balance with atomic conditional debit, idempotency validation, and transactional outbox (double-entry journal planned for v3).

Digital wallet and ledger monorepo with **KMP Compose** clients, **kotlin-inject**, **Room**, **Ktor**, **PostgreSQL**, and an **Angular** admin backoffice.

Fictional domain demonstrating modular client-server architecture, transactional outbox, and idempotent payment processing.

## Architecture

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
  PG[(PostgreSQL)]
  Android --> kmp
  Desktop --> kmp
  Web --> kmp
  Admin --> API
  kmp --> Room
  kmp --> KtorC
  KtorC --> API
  API --> PG
```

## Modules

| Path | Role |
|------|------|
| `shared/` | KMP: domain, data, Compose UI, DI graph |
| `androidApp/` | Android launcher |
| `desktopApp/` | JVM desktop launcher |
| `webApp/` | Wasm browser launcher |
| `backend/` | Ktor JVM API + Exposed + PostgreSQL |
| `admin/` | Angular backoffice (accounts, audit) |

## Stack

- **Clients:** Compose Multiplatform, kotlin-inject, Room (Android + Desktop), Ktor Client
- **Server:** Ktor, kotlinx.serialization, Exposed, PostgreSQL 16
- **Admin:** Angular (standalone components), calls REST API
- **Ops:** Docker Compose for Postgres, GitHub Actions CI
- **Database tests:** Backend concurrency and idempotency tests run against real **PostgreSQL 16** in CI (`OPENPAY_TEST_JDBC_URL`), defaulting to in-memory H2 locally.

## Prerequisites

- **JDK 21** (Gradle + backend)
- **Android SDK** (for `androidApp`; set `sdk.dir` in `local.properties`)
- **Node.js 20+** (for `admin`)
- **Docker** (for PostgreSQL)

## Quick start

### 1. Database

```bash
docker compose up -d
```

### 2. API

```bash
# Windows
.\gradlew.bat :backend:run

# macOS / Linux
./gradlew :backend:run
```

Health: http://localhost:8080/health

### 3. Android

```bash
.\gradlew.bat :androidApp:installDebug
```

- **Emulator:** API base URL `http://10.0.2.2:8080` (`shared/.../ApiConfig.android.kt`)
- **Physical device:** use `adb reverse tcp:8080 tcp:8080` or change the Android API config

### 4. Desktop

```bash
.\gradlew.bat :desktopApp:run
```

API base URL: `http://localhost:8080`

### 5. Web (Wasm)

```bash
.\gradlew.bat :webApp:wasmJsBrowserDevelopmentRun
```

API base URL: `http://localhost:8080` — CORS allows common local dev ports.

### 6. Admin

```bash
cd admin && npm install && npm start
```

http://localhost:4200 — API URL in `admin/src/environments/`

## API (MVP)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/health` | Liveness |
| GET | `/api/v1/accounts` | List accounts |
| GET | `/api/v1/accounts/{id}` | Account + balance |
| GET | `/api/v1/accounts/{id}/statement` | Transaction list (newest first) |
| POST | `/api/v1/payments` | Idempotent debit (`Idempotency-Key` header) |
| PATCH | `/api/v1/accounts/{id}/status` | Block / unblock account |
| GET | `/api/v1/audit` | Audit trail |

Payment errors return JSON `{ "error": "..." }`: **400** for invalid amount (`<= 0`), blank idempotency key, blocked accounts, insufficient funds, or missing accounts; **409 Conflict** when an `Idempotency-Key` is reused with a different `accountId` or `amountCents`.

## Capabilities & Scope

- Clean Architecture + offline-first statement cache (Room)
- Modular KMP boundaries in `shared`
- Atomic conditional debit, idempotency validation, audit trail
- Compile-time DI (kotlin-inject) on all KMP targets
- Full-stack delivery: mobile + API + admin + infra

## Architectural Decisions & Trade-offs

- **Transactional Outbox vs. dual-write:** `PaymentRepository.pay` performs an atomic conditional debit (`UPDATE accounts SET balance = balance - ? WHERE id = ? AND status = 'ACTIVE' AND balance >= ?`), inserts the debit transaction, and writes the `outbox_events` row (`payment.completed`) inside the **same** database transaction. A dual-write to an external webhook/broker inside the HTTP handler risks phantom events on DB rollback or lost events on network timeouts; the outbox trades slightly higher write latency (one extra row insert) for atomic consistency and replayability.
- **`Idempotency-Key` semantics:** Payments resolve the key from the non-blank `Idempotency-Key` header (falling back to the request body's `idempotencyKey`). Replays must match `(accountId, amountCents)` or the API returns `409 Conflict`. On concurrent unique-key races (`SQLState 23505`), the losing transaction rolls back cleanly and re-reads the winning payment. Trade-off: clients must generate a unique key per logical payment intent.
- **HMAC-SHA256 webhooks & Dead-Letter Queue (DLQ):** `HmacSigner` signs webhook payloads as `sha256=<hex>` and verifies using constant-time `MessageDigest.isEqual` to resist timing attacks. `WebhookDispatcher` applies deterministic jitter-free exponential backoff via `RetryPolicy` (`min(maxDelayMs, baseDelayMs * 2^(attempt - 1))`) and transitions exhausted rows to `DEAD_LETTER`. *Status:* `WebhookDispatcher` is currently a standalone component covered by unit tests and is not yet scheduled as a background worker in `Application.kt`; `OutboxRepository.fetchPending` performs an unlocked read (multi-replica workers will need `FOR UPDATE SKIP LOCKED` or an in-flight lease transition).
- **Offline-first KMP store-and-forward queue:** `OfflinePaymentQueue` in `shared/src/commonMain` uses pure Kotlin (`kotlinx.serialization` + `kotlinx.datetime`) so it compiles identically on Android, Desktop, and Wasm without platform storage lock-in. It preserves FIFO order, deduplicates by `idempotencyKey`, supports backoff + DLQ, and exposes `exportJson()`/`importJson()` for host-app persistence. *Status:* currently standalone and exercised via `commonTest`; it is not yet wired into `PaymentRepositoryImpl`.
- **API contract tracking:** Public REST, webhook, and KMP SDK contracts are documented in [docs/public-api-contract.md](./docs/public-api-contract.md) instead of enabling `binary-compatibility-validator` prematurely on a multi-target KMP + Compose + Wasm + Room graph.

### Load testing with `k6`

A runnable script is provided at `loadtest/k6_ledger.js` targeting `POST /api/v1/payments` with unique `Idempotency-Key` headers. Real benchmark results have not been collected yet — run it against your own environment to capture baselines. The script treats HTTP `400` as an expected status so `http_req_failed` does not trip once the demo account balance runs out; seed a higher balance or reset between runs to measure sustained debits:

```bash
k6 run -e BASE_URL=http://localhost:8080 -e ACCOUNT_ID=<uuid> -e VUS=10 -e DURATION=30s loadtest/k6_ledger.js
```

## Docs

- [Architecture](./docs/architecture.md)
- [ADR 001 — Offline-first statement](./docs/adr/001-offline-first-statement.md)
- [Public API Contract](./docs/public-api-contract.md)

## License

MIT — see [LICENSE](./LICENSE).
