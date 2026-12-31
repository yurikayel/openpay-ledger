# On-Call Playbook

Operational runbook for **OpenPay Ledger** backend incidents. Every endpoint, metric, environment variable, and code symbol below matches the repository implementation.

## Quick Reference

| Signal | Endpoint / Metric / Env Var | Source |
| --- | --- | --- |
| Readiness & DB check | `GET /health` (`200` `{"status":"ok","database":"up"}` / `503` `{"status":"degraded","database":"down"}`) | `routes/Routes.kt` (`checkDatabaseConnection`) |
| Prometheus metrics | `GET /metrics` | `observability/LedgerMetrics.kt` |
| Balance reconciliation | `GET /api/v1/admin/reconcile` (admin auth) | `repo/LedgerRepository.kt` (`reconcile`) |
| Outbox inspection | `GET /api/v1/admin/outbox?status=DEAD_LETTER&limit=50` (admin auth) | `repo/OutboxRepository.kt` (`listSummaries`) |
| Outbox DLQ replay | `POST /api/v1/admin/outbox/{id}/replay` (admin auth) | `repo/OutboxRepository.kt` (`replayDeadLetter`) |
| Audit trail | `GET /api/v1/audit?limit=50&actor=...&action=...` (admin auth) | `repo/Repositories.kt` (`AuditRepository`) |
| BFF account overview | `GET /api/v1/bff/accounts/{id}/overview?limit=10` | `bff/AccountOverviewBff.kt` |
| BFF Redis cache errors | `openpay_bff_cache_errors_total{backend="redis",op="get|put|invalidate"}` / `REDIS_URL` | `cache/RedisResponseCache.kt` |
| API rate limit rejections | `openpay_rate_limit_rejected_total` / `OPENPAY_RATE_LIMIT_RPS`, `OPENPAY_RATE_LIMIT_BURST` | `security/RateLimiter.kt` |
| Structured access logs | `requestId=<id> method=<method> path=<path> status=<status> durationMs=<ms>` | `observability/RequestContext.kt` |
| Observability-as-Code | `observability/prometheus-alerts.yml`, `observability/grafana-dashboard.json` (validated offline; import into your monitoring stack) | `scripts/check_observability.py` |

All admin calls authenticate with either `X-Admin-Api-Key: <key>` or `Authorization: Bearer <jwt>` (HS256 with `scope` containing `ledger:admin`). Set `AUTH_HEADER` in your shell before running the commands below:

```bash
# Option A: API key (replace placeholder with your active key)
export AUTH_HEADER="X-Admin-Api-Key: ${OPENPAY_ADMIN_API_KEY}"

# Option B: OAuth2/OIDC-compatible HS256 JWT (requires scope: ledger:admin)
# export AUTH_HEADER="Authorization: Bearer ${ADMIN_JWT}"
```

---

## 1. Stuck or Growing `DEAD_LETTER` Outbox Queue

### Symptoms
- `openpay_outbox_dlq` gauge rising or staying `> 0`.
- `openpay_outbox_pending` growing while `OutboxWorker` is enabled (`OUTBOX_WORKER_ENABLED=true`).
- Downstream webhook consumer reporting missing `payment.completed` or `PAYMENT_REFUNDED` events.

### Triage
1. Confirm metrics:
   ```bash
   curl -s http://localhost:8080/metrics | grep -E 'openpay_outbox_(pending|dlq|replayed_total)'
   ```
2. Verify whether the worker is enabled (`OUTBOX_WORKER_ENABLED=true`) and check `WEBHOOK_TARGET_URL`, `OUTBOX_POLL_INTERVAL_MS` (default `5000`), `OUTBOX_BATCH_SIZE` (default `50`), and `OUTBOX_LEASE_SECONDS` (default `30`).
3. List dead-letter summaries via API (raw payloads are omitted and `lastError` is single-line, truncated to 500 chars):
   ```bash
   curl -s -H "$AUTH_HEADER" "http://localhost:8080/api/v1/admin/outbox?status=DEAD_LETTER&limit=50"
   ```
4. Inspect PostgreSQL if you need aggregate grouping by `event_type` or `last_error`:
   ```sql
   SELECT event_type, status, COUNT(*), MIN(created_at) AS oldest
   FROM outbox_events
   WHERE status IN ('PENDING', 'FAILED', 'DEAD_LETTER')
   GROUP BY event_type, status
   ORDER BY oldest ASC;
   ```
5. Check whether failures are caused by:
   - Downstream HTTP `5xx` / timeouts / DNS outages (fix target before replaying).
   - HMAC mismatch on the receiver (`WEBHOOK_SIGNING_SECRET` rotated on only one side).
   - Schema/validation rejection (`HTTP 4xx` from consumer).

### Mitigation & Replay
1. Confirm the downstream receiver is healthy and accepts the active signing secret.
2. Replay affected rows via the **Admin UI** (`admin/`, `http://localhost:4200`) or API:
   ```bash
   curl -i -X POST -H "$AUTH_HEADER" -H "X-Admin-Actor: oncall-ops" \
     "http://localhost:8080/api/v1/admin/outbox/<event-uuid>/replay"
   ```
   - `200 OK`: atomically resets row to `PENDING` (`attempts = 0`, `next_attempt_at = now`, `last_error = null`), records an `OUTBOX_REPLAY` audit event, and increments `openpay_outbox_replayed_total`.
   - `409 Conflict`: event is not in `DEAD_LETTER` status (already `PENDING`, `FAILED`, or `SENT`).
   - `404 Not Found`: unknown event UUID.
3. Rows are claimed safely across multiple replicas via PostgreSQL `FOR UPDATE SKIP LOCKED` (`OutboxRepository.claimPending`). Default retry ceiling is `DEFAULT_MAX_ATTEMPTS = 5` with deterministic exponential backoff (`RetryPolicy`).

### Verification
- Verify `openpay_outbox_dlq` drops to `0`, `openpay_outbox_replayed_total` increments, and the event status transitions to `SENT` via `GET /api/v1/admin/outbox?status=SENT&limit=10`.
- Verify the receiver validates `X-OpenPay-Signature: sha256=<hex>` using constant-time `MessageDigest.isEqual` (`HmacSigner.verify`) over the raw JSON body alongside `X-OpenPay-Event-Id` and `X-OpenPay-Event-Type`.
- Confirm audit trail entry exists:
  ```bash
  curl -s -H "$AUTH_HEADER" "http://localhost:8080/api/v1/audit?action=OUTBOX_REPLAY&limit=20"
  ```

---

## 2. DB Connection Pool Exhaustion / `/health` Returning `503`

### Symptoms
- `GET /health` returns `503 Service Unavailable` with `{"status":"degraded","database":"down"}`.
- Backend logs show HikariCP connection timeout exceptions or `Unhandled request error`.
- Elevated `durationMs` in structured access logs (`requestId=... status=500`).

### Facts in Code
- `DatabaseFactory.init()` configures `HikariDataSource` with `maximumPoolSize = 5` (`backend/src/main/kotlin/com/openpay/ledger/backend/db/DatabaseFactory.kt`).
- `GET /health` executes `SELECT 1` inside an Exposed transaction (`checkDatabaseConnection()`).
- On PostgreSQL startup (`DATABASE_URL` starting with `jdbc:postgresql:`), Flyway runs `V1__baseline.sql`, `V2__double_entry.sql`, and `V3__compensating_refunds.sql`.

### Triage
1. Check `/health` and PostgreSQL readiness directly:
   ```bash
   curl -i http://localhost:8080/health
   pg_isready -U "${DATABASE_USER:-openpay}" -d openpay
   ```
2. Inspect active connections and lock waits in PostgreSQL:
   ```sql
   SELECT state, wait_event_type, wait_event, COUNT(*), MAX(now() - query_start) AS max_age
   FROM pg_stat_activity
   WHERE datname = current_database()
   GROUP BY state, wait_event_type, wait_event
   ORDER BY COUNT(*) DESC;
   ```
3. Check for long-running or blocking transactions (note: `OutboxRepository.claimPending` holds row locks briefly during `FOR UPDATE SKIP LOCKED`, and `AccountOverviewBff` fans out 3 concurrent DB reads on `Dispatchers.IO` per cache miss — heavy concurrent BFF traffic can saturate `maximumPoolSize = 5`):
   ```sql
   SELECT pid, state, now() - query_start AS duration, left(query, 120) AS query
   FROM pg_stat_activity
   WHERE datname = current_database() AND state <> 'idle'
   ORDER BY duration DESC;
   ```
4. Check `flyway_schema_history` if the failure started immediately after a deploy:
   ```sql
   SELECT installed_rank, version, description, success, installed_on
   FROM flyway_schema_history
   ORDER BY installed_rank DESC
   LIMIT 10;
   ```

### Mitigation & Rollback
1. If PostgreSQL is down or unreachable, restore DB availability / network route; check `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD`.
2. If a runaway query holds locks, terminate only the offending backend PID after confirming it is safe (`SELECT pg_terminate_backend(<pid>);`).
3. If a deploy introduced pool contention (e.g., BFF fan-out saturating `maximumPoolSize = 5`), roll back the backend deployment or temporarily reduce inbound concurrency at the ingress. Increasing `maximumPoolSize` requires a code change in `DatabaseFactory.kt` (not currently env-driven).
4. After a failed startup migration, never manually mutate `journal_entries` or `ledger_lines` (protected by `prevent_ledger_mutation()` triggers); roll back the image and inspect `flyway_schema_history`.

### Verification
- `GET /health` returns `200 OK` with `{"status":"ok","database":"up"}`.
- `GET /api/v1/admin/reconcile` returns `"balanced": true` and empty `discrepancies`.

---

## 3. Concurrent Lost-Update / Double-Refund `409 Conflict` Spikes

### Symptoms
- Spike in `openpay_payments_total{outcome="conflict"}` or `openpay_refunds_total{status="conflict"}`.
- Clients receiving `409 Conflict` on `POST /api/v1/payments` or `POST /api/v1/payments/{id}/refund`.

### Expected Behavior vs. Bug Triage
- **Expected `409` on payments (`IdempotencyConflictException`):** `Idempotency-Key` reused with a different `(accountId, amountCents, type)` tuple. Same-parameter retries return `200 OK` (`outcome="idempotent"`). Concurrent `SQLState 23505` races roll back cleanly and re-read the winning transaction.
- **Expected `409` on refunds (`RefundOutcome.Conflict`):**
  - Payment already `REFUNDED` with a different `Idempotency-Key`.
  - Transaction type is not `DEBIT` (e.g., trying to refund a `CREDIT`).
  - Transaction status is not `COMPLETED`.
  - `Idempotency-Key` reused for a different ledger entry.
  - Insufficient `merchant-clearing` balance (`ClearingBalanceException`).

### Triage
1. Check outcome distributions:
   ```bash
   curl -s http://localhost:8080/metrics | grep -E 'openpay_(payments|refunds)_total'
   ```
2. Correlate client `X-Request-Id` values with structured access logs (`requestId=<id> method=POST path=/api/v1/payments... status=409`).
3. Inspect a specific payment summary (omits `idempotencyKey`) and account journal:
   ```bash
   curl -s -H "$AUTH_HEADER" "http://localhost:8080/api/v1/payments/<payment-uuid>"
   curl -s "http://localhost:8080/api/v1/accounts/<account-uuid>/journal?limit=20"
   ```
4. Check audit trail for repeated refund attempts:
   ```bash
   curl -s -H "$AUTH_HEADER" "http://localhost:8080/api/v1/audit?action=PAYMENT_REFUNDED&limit=50"
   ```
5. Run the double-entry reconciliation invariant check immediately:
   ```bash
   curl -s -H "$AUTH_HEADER" "http://localhost:8080/api/v1/admin/reconcile"
   ```
   - Verify `"balanced": true`, `"discrepancies": []`, and `totalDebitCents == totalCreditCents`.
   - Remember: `journal_entries` and `ledger_lines` are strictly append-only (`trg_journal_entries_immutable`, `trg_ledger_lines_immutable`).

### Mitigation
- If `balanced == true`: the database invariants held (`UPDATE accounts SET balance = balance - ? WHERE id = ? AND status = 'ACTIVE' AND balance >= ?` and conditional `COMPLETED -> REFUNDED` prevented double-spend/double-refund). Fix the calling client's `Idempotency-Key` reuse or retry logic.
- If `balanced == false` (severity-1 incident): freeze affected accounts via `PATCH /api/v1/accounts/{id}/status` (`{"blocked": true}`), capture the full `reconcile` JSON output, preserve DB state and access logs, and investigate offending transactions before posting compensating `ADJUSTMENT` journal entries (never `UPDATE`/`DELETE` ledger rows).

---

## 4. BFF `CircuitBreaker` `OPEN` / `partial: true` Responses

### Symptoms
- `GET /api/v1/bff/accounts/{id}/overview` returns `200 OK` with `"partial": true`, non-empty `degradedSections` (`statement`, `journal`, or `outbox`), and `Cache-Control: no-store` (`X-Cache: MISS`).
- `openpay_bff_requests_total{cache="miss",partial="true"}` and `openpay_bff_degraded_sections_total{section="statement|journal|outbox"}` rising.
- Logs warn: `BFF section '<name>' timed out after 1500ms` or `BFF section '<name>' skipped because circuit breaker is open`.

### Facts in Code
- Three independent coroutine-safe breakers (`resilience/CircuitBreaker.kt`): `bff.statement`, `bff.journal`, `bff.outbox`.
- Defaults: `failureThreshold = 3` consecutive failures/timeouts, `openDurationMs = 30_000L` (30s before `HALF_OPEN` probe), `halfOpenSuccessThreshold = 1`.
- Per-section timeout: `DEFAULT_SECTION_TIMEOUT_MS = 1_500L`.
- Cache seam: default `InMemoryTtlCache` when `REDIS_URL` is blank/unset; `RedisResponseCache` (fail-open, `200ms` timeout) when `REDIS_URL` is set (`DEFAULT_CACHE_TTL_MS = 5_000L`, key `bff:overview:{id}:{limit}`). Partial responses are **never cached** so degradations cannot poison cache reads.

### Triage
1. Isolate the degraded section(s):
   ```bash
   curl -s http://localhost:8080/metrics | grep -E 'openpay_bff_(requests|degraded_sections)_total'
   ```
2. Hit the corresponding underlying read endpoint directly with timing:
   - `statement` -> `GET /api/v1/accounts/{id}/statement?limit=10`
   - `journal` -> `GET /api/v1/accounts/{id}/journal?limit=10`
   - `outbox` -> `GET /api/v1/admin/outbox?limit=10` (or check `outbox_events` index/bloat in PostgreSQL)
3. Check DB connection saturation (Section 2 above): because each BFF cache miss executes 3 parallel queries on `Dispatchers.IO`, slow queries or pool contention (`maximumPoolSize = 5`) can trigger `1_500ms` timeouts and trip all three breakers together.

### Recovery & Verification
- Breakers transition automatically `OPEN -> HALF_OPEN` after `30s`; the first succeeding probe closes the breaker (`CLOSED`).
- Note that breaker state and `InMemoryTtlCache` live in process memory per replica (there is no runtime manual reset endpoint). Restarting a single replica clears stuck state only if the root cause is already resolved.
- Confirm recovery when `GET /api/v1/bff/accounts/{id}/overview` returns `"partial": false`, `"degradedSections": []`, and `Cache-Control: private, max-age=5` (second request returns `X-Cache: HIT`).

---

## 5. Redis Cache Degradation (`openpay_bff_cache_errors_total` Rising)

### Symptoms
- `openpay_bff_cache_errors_total{backend="redis",op="get|put|invalidate"}` increasing.
- Logs emit concise warnings: `Redis cache <op> failed (<reason>); failing open`.
- BFF responses still return **`200 OK`** (`X-Cache: MISS`, `partial: false`), though database read QPS increases because reads bypass Redis.

### Facts in Code
- `RedisResponseCache` (`backend/src/main/kotlin/com/openpay/ledger/backend/cache/RedisResponseCache.kt`) activates only when `REDIS_URL` is set; otherwise `InMemoryTtlCache` is used.
- Default command and connect timeout: `DEFAULT_COMMAND_TIMEOUT_MS = 200L`; reconnect backoff: `DEFAULT_CONNECT_RETRY_BACKOFF_MS = 5_000L`; Lettuce `DisconnectedBehavior.REJECT_COMMANDS` prevents command queueing stalls.
- Logs deliberately omit `REDIS_URL` and credentials; malformed JSON entries trigger fail-open (`get` returns `null`).

### Triage
1. Confirm the error breakdown by operation:
   ```bash
   curl -s http://localhost:8080/metrics | grep openpay_bff_cache_errors_total
   ```
2. Verify Redis health and latency (Docker Compose uses `redis:7-alpine`):
   ```bash
   docker exec openpay-redis redis-cli ping
   docker exec openpay-redis redis-cli --latency -c 5
   ```
3. Check whether BFF reads are saturating PostgreSQL (`maximumPoolSize = 5`, Section 2) while Redis is degraded.
4. Check `REDIS_URL` presence **without printing secret values**:
   ```bash
   docker exec openpay-backend sh -c 'if [ -n "$REDIS_URL" ]; then echo "REDIS_URL=SET"; else echo "REDIS_URL=UNSET"; fi'
   ```

### Mitigation & Recovery
- If Redis is down or restarting: no backend crash occurs (fail-open keeps `/api/v1/bff/accounts/{id}/overview` at `200 OK`). Restore Redis availability and wait up to `5s` (`DEFAULT_CONNECT_RETRY_BACKOFF_MS`) for automatic reconnection.
- If a bad writer injected corrupted JSON payloads into `bff:overview:*` keys, delete only the affected key(s) in Redis (`DEL bff:overview:<account-uuid>:<limit>`); the next BFF read repopulates the JSON envelope cleanly.
- Emergency fallback: unset `REDIS_URL` and restart replicas to run on per-instance `InMemoryTtlCache` until Redis is stabilized (monitor DB connection pool headroom).

### Verification
- `docker exec openpay-redis redis-cli ping` returns `PONG`.
- `openpay_bff_cache_errors_total` stops increasing.
- Two consecutive requests to `GET /api/v1/bff/accounts/{id}/overview` return `X-Cache: MISS` then `X-Cache: HIT`.

---

## 6. Auth Outage (`503` Fail-Closed) & Key / JWT Secret Rotation

### Symptoms
- All admin endpoints return `503 Service Unavailable` with `{"error":"Admin authentication is not configured"}`.
- Startup logs show: `OPENPAY_ADMIN_API_KEY and OPENPAY_JWT_SECRET are unset and OPENPAY_ALLOW_INSECURE_ADMIN is not true; administrative endpoints will fail closed (HTTP 503).`
- Or spike in `401 Unauthorized` / `403 Forbidden` after a secret or issuer/audience change.

### Triage
1. Verify which env vars are present in the running container/process **without printing secret values**:
   ```bash
   docker exec openpay-backend sh -c '
     for v in OPENPAY_ADMIN_API_KEY OPENPAY_JWT_SECRET OPENPAY_JWT_ISSUER OPENPAY_JWT_AUDIENCE OPENPAY_ALLOW_INSECURE_ADMIN; do
       eval val=\$$v
       if [ -n "$val" ]; then echo "$v=SET"; else echo "$v=UNSET"; fi
     done
   '
   ```
2. Check startup logs (no secrets are logged):
   - `Admin API key authentication enabled (X-Admin-Api-Key).`
   - `Admin JWT Bearer authentication enabled (Authorization).`
   - `OPENPAY_JWT_SECRET is shorter than the recommended 32 bytes for HS256.` (warning only; rotate to `>= 32` random bytes).
3. If JWT requests return `401`:
   - Confirm header uses `Authorization: Bearer <token>` with no embedded whitespace.
   - Confirm token header pins `"alg": "HS256"` (`"none"` and other algorithms are rejected).
   - Confirm clock skew (`exp` must be in the future; `nbf`, if present, must be `<= now`).
   - Confirm exact match with `OPENPAY_JWT_ISSUER` and `OPENPAY_JWT_AUDIENCE` (string or array membership).
4. If JWT requests return `403`:
   - Confirm the token's space-delimited `scope` claim includes exact token `ledger:admin`.
5. If API key requests return `403`:
   - Confirm `X-Admin-Api-Key` matches `OPENPAY_ADMIN_API_KEY` (compared via SHA-256 + `MessageDigest.isEqual`). Note: in `API_KEY_OR_JWT` mode, supplying an invalid `X-Admin-Api-Key` still fails closed with `403` even if a valid Bearer JWT is also present.

### Zero-Downtime Rotation Procedure (API Key <-> JWT)
Because `AdminAuthConfig` supports **both** `OPENPAY_ADMIN_API_KEY` and `OPENPAY_JWT_SECRET` simultaneously (`AdminAuthMode.API_KEY_OR_JWT`), rotate credentials without downtime:

1. **Rotating `OPENPAY_ADMIN_API_KEY` using JWT as bridge:**
   - Ensure `OPENPAY_JWT_SECRET` (>= 32 random bytes), `OPENPAY_JWT_ISSUER`, and `OPENPAY_JWT_AUDIENCE` are configured and verified with a short-lived `ledger:admin` token.
   - Switch automation/operators to `Authorization: Bearer <jwt>`.
   - Update `OPENPAY_ADMIN_API_KEY` in the deployment secret store and perform a rolling restart.
   - Verify old API key returns `403` and new API key returns `200`.
2. **Rotating `OPENPAY_JWT_SECRET` using API key as bridge:**
   - Ensure `OPENPAY_ADMIN_API_KEY` is active and verified.
   - Temporarily switch callers to `X-Admin-Api-Key` (or drain old JWT TTLs).
   - Deploy the new `OPENPAY_JWT_SECRET` (>= 32 random bytes), restart backend instances, and begin minting tokens with the new secret.
   - Verify old tokens return `401` and newly minted `ledger:admin` tokens return `200`.
3. **Never** set `OPENPAY_ALLOW_INSECURE_ADMIN=true` in shared, staging, or production environments.

### Verification
- `GET /api/v1/admin/reconcile` returns `401` with no credentials, `403` with invalid API key or insufficient JWT scope, and `200` with valid credentials.
- `GET /api/v1/audit?limit=10` shows `admin:api-key:<actor>` or `admin:jwt:<sanitized-sub>` (never raw tokens or API keys).

---

## 7. API Rate Limit Spikes (`429 Too Many Requests`)

### Symptoms
- Clients calling `/api/v1/*` receive `429 Too Many Requests` with `{"error":"Rate limit exceeded"}`, `Retry-After`, `X-RateLimit-Limit`, and `X-RateLimit-Remaining: 0`.
- `openpay_rate_limit_rejected_total` counter increasing.
- `/health/live`, `/health/ready`, and `/metrics` remain `200 OK` (always exempt).

### Triage
1. Check rejection rate:
   ```bash
   curl -s http://localhost:8080/metrics | grep openpay_rate_limit_rejected_total
   ```
2. Inspect structured access logs for `status=429` bursts and correlate by `requestId` / path.
3. Verify current limits (`OPENPAY_RATE_LIMIT_RPS`, default `100`; `OPENPAY_RATE_LIMIT_BURST`, default `200`). Note that keying uses direct peer IP (`call.request.local.remoteAddress`), so a single reverse proxy/NAT without per-tenant gateway limits can aggregate multiple callers into one bucket.

### Mitigation & Recovery
- Raise `OPENPAY_RATE_LIMIT_RPS` / `OPENPAY_RATE_LIMIT_BURST` (or temporarily set either to `0` to disable during an emergency) and restart replicas.
- For multi-replica deployments behind a proxy/LB, enforce global per-tenant/IP rate limits at the ingress or API gateway layer.
- Confirm `openpay_rate_limit_rejected_total` stabilizes and callers receive `X-RateLimit-Remaining > 0`.
