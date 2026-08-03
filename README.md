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
- **Ops:** Docker Compose for Postgres, GitHub Actions (planned)

## Quick start

### 1. Database

```bash
docker compose up -d
```

### 2. API

```bash
./gradlew :backend:run
# http://localhost:8080/health
```

### 3. Android

```bash
./gradlew :androidApp:installDebug
# Emulator: API base URL 10.0.2.2:8080 (see shared NetworkConfig)
```

### 4. Desktop

```bash
./gradlew :desktopApp:run
```

### 5. Admin

```bash
cd admin && npm install && npm start
# http://localhost:4200
```

## API (MVP)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/health` | Liveness |
| GET | `/api/v1/accounts` | List accounts (admin) |
| GET | `/api/v1/accounts/{id}` | Account + balance |
| GET | `/api/v1/accounts/{id}/statement` | Paginated transactions |
| POST | `/api/v1/payments` | Idempotent debit (`Idempotency-Key` header) |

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

MIT
