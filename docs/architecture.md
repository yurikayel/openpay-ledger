# Architecture

## Layers (shared KMP)

```
presentation/   Compose screens, ViewModels, UiState
domain/         Models, repository interfaces, use cases
data/           Room DAOs, Ktor API, repository implementations
di/             kotlin-inject components (expect/actual engines)
```

**Dependency rule:** presentation → domain ← data. Domain has zero Android/Compose imports.

## Data flow

1. UI collects intent → ViewModel
2. Use case orchestrates repository
3. Repository reads Room `Flow` (SSOT) and refreshes from Ktor in background
4. On payment, optimistic UI optional; server is source of truth for balance

## Backend

- **Ktor** with `ContentNegotiation` (JSON), `StatusPages`, CORS for admin
- **Exposed** DSL maps to PostgreSQL tables in `init.sql`
- **Idempotency:** `Idempotency-Key` header stored on `transactions`; replays return same response
- **Audit:** mutating admin actions append `audit_events`

## Admin (Angular)

- Standalone components, `HttpClient`, simple table views
- Account list, block/unblock, audit log viewer
- Environment files point to `http://localhost:8080`

## Targets

| Target | Room | Notes |
|--------|------|-------|
| Android | Yes | Primary; WorkManager sync (stretch) |
| Desktop JVM | Yes | Same schema as Android |
| Wasm Web | No (MVP) | Remote-only; Room when KMP web support matures |

## Security (portfolio scope)

- No real PCI data; demo credentials only
- CORS restricted to localhost in dev
- Stretch: JWT for admin, certificate pinning on mobile
