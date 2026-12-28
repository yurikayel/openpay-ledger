import http from 'k6/http';
import { check, sleep } from 'k6';

// Runnable k6 load test for OpenPay Ledger POST /api/v1/payments with Idempotency-Key and X-Request-Id.
// Usage:
//   k6 run -e BASE_URL=http://localhost:8080 -e ACCOUNT_ID=<uuid> loadtest/k6_ledger.js
// Optional post-run reconciliation verification:
//   k6 run -e BASE_URL=http://localhost:8080 -e ADMIN_API_KEY=<key> loadtest/k6_ledger.js
// Real benchmark results have not been collected yet; run against your own environment to capture baselines.
// Note: HTTP 400 is treated as an expected status so `http_req_failed` does not trip once the
// demo account balance drains to zero; re-seed or raise the balance to measure sustained debits.

http.setResponseCallback(http.expectedStatuses(200, 400));

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const ACCOUNT_ID = __ENV.ACCOUNT_ID || '';
const ADMIN_API_KEY = (__ENV.ADMIN_API_KEY || '').trim();
const AMOUNT_CENTS = Number(__ENV.AMOUNT_CENTS || '100');

const SYSTEM_ACCOUNT_IDS = new Set([
  '00000000-0000-0000-0000-000000000001', // OpenPay Treasury
  '00000000-0000-0000-0000-000000000002', // OpenPay Merchant Clearing
]);

export const options = {
  vus: Number(__ENV.VUS || '10'),
  duration: __ENV.DURATION || '30s',
  thresholds: {
    http_req_failed: ['rate<0.05'],
    http_req_duration: ['p(95)<500'],
  },
};

function getHeaderCaseInsensitive(headers, targetName) {
  const lower = targetName.toLowerCase();
  for (const key of Object.keys(headers || {})) {
    if (key.toLowerCase() === lower) {
      return headers[key];
    }
  }
  return undefined;
}

function pickCustomerAccount(accounts) {
  const customers = accounts.filter((a) => !SYSTEM_ACCOUNT_IDS.has(a.id));
  const fundedActive = customers.find((a) => a.status === 'ACTIVE' && a.balanceCents >= AMOUNT_CENTS);
  if (fundedActive) {
    return fundedActive.id;
  }
  if (customers.length > 0) {
    return customers[0].id;
  }
  throw new Error('No customer accounts available; seed database or pass -e ACCOUNT_ID=<uuid>');
}

export function setup() {
  const health = http.get(`${BASE_URL}/health`);
  check(health, { 'health status is 200': (r) => r.status === 200 });

  const metrics = http.get(`${BASE_URL}/metrics`);
  check(metrics, {
    'metrics status is 200': (r) => r.status === 200,
    'metrics exposes openpay_payments_total': (r) => (r.body || '').includes('openpay_payments_total'),
  });

  if (ACCOUNT_ID) {
    return { accountId: ACCOUNT_ID };
  }
  const accountsRes = http.get(`${BASE_URL}/api/v1/accounts`);
  check(accountsRes, { 'accounts status is 200': (r) => r.status === 200 });
  const accounts = accountsRes.json();
  if (!Array.isArray(accounts) || accounts.length === 0) {
    throw new Error('No accounts available; seed database or pass -e ACCOUNT_ID=<uuid>');
  }
  return { accountId: pickCustomerAccount(accounts) };
}

export default function (data) {
  const requestId = `k6-${__VU}-${__ITER}`;
  const idempotencyKey = `k6-${__VU}-${__ITER}-${Date.now()}`;
  const payload = JSON.stringify({
    accountId: data.accountId,
    amountCents: AMOUNT_CENTS,
    counterparty: 'k6-loadtest-merchant',
    idempotencyKey,
  });

  const params = {
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': idempotencyKey,
      'X-Request-Id': requestId,
    },
  };

  const response = http.post(`${BASE_URL}/api/v1/payments`, payload, params);
  check(response, {
    'payment returns 200 or 400': (r) => r.status === 200 || r.status === 400,
    'response echoes X-Request-Id': (r) => getHeaderCaseInsensitive(r.headers, 'X-Request-Id') === requestId,
  });
  sleep(0.1);
}

export function teardown() {
  if (!ADMIN_API_KEY) {
    return;
  }
  const reconcileRes = http.get(`${BASE_URL}/api/v1/admin/reconcile`, {
    headers: { 'X-Admin-Api-Key': ADMIN_API_KEY },
  });
  check(reconcileRes, {
    'reconcile returns 200': (r) => r.status === 200,
    'reconcile reports balanced ledger': (r) => {
      try {
        return r.json().balanced === true;
      } catch (_err) {
        return false;
      }
    },
  });
}
