# ADR 001: Offline-first statement cache

## Status

Accepted

## Context

Wallet users expect instant statement access. Banking apps cannot block the UI on network round-trips. The portfolio must demonstrate senior mobile architecture (Globant SDK / Itaú-grade UX patterns) without proprietary code.

## Decision

- **Room** is the single source of truth for the statement list in the UI.
- `StatementRepository` exposes `Flow<List<Transaction>>` from Room.
- Background sync via Ktor fetches `/statement` and upserts into Room.
- Balance on home screen may be stale briefly; pull-to-refresh forces sync.

## Consequences

- Positive: fast UI, testable repository, works on flaky networks (Atlantic Solutions / POS heritage).
- Negative: Web (Wasm) target skips Room in MVP; uses network-only path.
- Trade-off: eventual consistency acceptable for read model; payments always confirmed by server response.
