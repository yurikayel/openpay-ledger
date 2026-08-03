# OpenPay Ledger

Senior-grade portfolio monorepo: digital wallet with **KMP Compose** clients, **kotlin-inject**, **Room**, **Ktor**, **PostgreSQL**, and an **Angular** admin backoffice.

Inspired by banking/SDK experience (high-traffic Android, critical releases, modular architecture) — fictional domain, production-shaped engineering.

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

Payment errors return **400** with JSON `{ "error": "..." }` for blocked accounts, insufficient funds, or missing accounts.

## Senior competencies exercised

- Clean Architecture + offline-first statement cache (Room)
- SDK-style module boundaries in `shared`
- Idempotent payments, audit trail
- Compile-time DI (kotlin-inject) on all KMP targets
- Full-stack delivery: mobile + API + admin + infra

## Docs

- [Architecture](./docs/architecture.md)
- [ADR 001 — Offline-first statement](./docs/adr/001-offline-first-statement.md)

## License

MIT — see [LICENSE](./LICENSE).
