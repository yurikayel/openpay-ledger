import http from 'k6/http';
import { check, sleep } from 'k6';

// Runnable k6 load test for OpenPay Ledger POST /api/v1/payments with Idempotency-Key.
// Usage:
//   k6 run -e BASE_URL=http://localhost:8080 -e ACCOUNT_ID=<uuid> loadtest/k6_ledger.js
// Real benchmark results have not been collected yet; run against your own environment to capture baselines.
// Note: HTTP 400 is treated as an expected status so `http_req_failed` does not trip once the
// demo account balance drains to zero; re-seed or raise the balance to measure sustained debits.

http.setResponseCallback(http.expectedStatuses(200, 400));

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const ACCOUNT_ID = __ENV.ACCOUNT_ID || '';
const AMOUNT_CENTS = Number(__ENV.AMOUNT_CENTS || '100');

export const options = {
  vus: Number(__ENV.VUS || '10'),
  duration: __ENV.DURATION || '30s',
  thresholds: {
    http_req_failed: ['rate<0.05'],
    http_req_duration: ['p(95)<500'],
  },
};

export function setup() {
  const health = http.get(`${BASE_URL}/health`);
  check(health, { 'health status is 200': (r) => r.status === 200 });

  if (ACCOUNT_ID) {
    return { accountId: ACCOUNT_ID };
  }
  const accountsRes = http.get(`${BASE_URL}/api/v1/accounts`);
  check(accountsRes, { 'accounts status is 200': (r) => r.status === 200 });
  const accounts = accountsRes.json();
  if (!Array.isArray(accounts) || accounts.length === 0) {
    throw new Error('No accounts available; seed database or pass -e ACCOUNT_ID=<uuid>');
  }
  return { accountId: accounts[0].id };
}

export default function (data) {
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
    },
  };

  const response = http.post(`${BASE_URL}/api/v1/payments`, payload, params);
  check(response, {
    'payment returns 200 or 400': (r) => r.status === 200 || r.status === 400,
  });
  sleep(0.1);
}
