# OpenPay Admin

Angular backoffice for **OpenPay Ledger**.

## Run

```bash
npm install
npm start
```

Open http://localhost:4200 (API must be running on :8080).

## Features

- Optional in-memory `X-Admin-Api-Key` session input for protected admin endpoints (never persisted to `localStorage` or `sessionStorage`)
- Ledger reconciliation panel (`GET /api/v1/admin/reconcile`) showing balanced status and account discrepancies
- Outbox dead-letter replay panel (`POST /api/v1/admin/outbox/{id}/replay`)
- List accounts and balances
- Block / unblock accounts (writes audit events)
- Audit log viewer

## Checks

```bash
npm run typecheck
npm test
npm run build
```
