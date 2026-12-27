# ADR 001: Offline-first statement cache

## Status

Accepted

## Context

Wallet users expect instant statement access. Banking apps cannot block the UI on network round-trips. The app should demonstrate resilient offline-first mobile architecture without proprietary code.

## Decision

- **Room** is the single source of truth for the statement list in the UI.
- `StatementRepository` exposes `Flow<List<Transaction>>` from Room.
- Background sync via Ktor fetches `/statement` and upserts into Room.
- Balance on home screen may be stale briefly; pull-to-refresh forces sync.

## Consequences

- Positive: fast UI, testable repository, works on flaky mobile and POS networks.
- Negative: Web (Wasm) target skips Room in MVP; uses network-only path.
- Trade-off: eventual consistency acceptable for read model; payments always confirmed by server response.
