import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import adminClient from '../dist/out-tsc/spec/admin-client.js';
import outboxControllerMod from '../dist/out-tsc/spec/outbox-controller.js';
import refundControllerMod from '../dist/out-tsc/spec/refund-controller.js';

const {
  ADMIN_API_KEY_HEADER,
  IDEMPOTENCY_KEY_HEADER,
  AdminApiKeyStore,
  DEFAULT_AUDIT_LIMIT,
  DEFAULT_OUTBOX_LIMIT,
  OUTBOX_STATUS_OPTIONS,
  buildAccountStatusUrl,
  buildAccountsUrl,
  buildAdminHeaders,
  buildAuditUrl,
  buildOutboxListUrl,
  buildOutboxReplayUrl,
  buildPaymentLookupUrl,
  buildPaymentRefundUrl,
  buildReconcileUrl,
  buildRefundHeaders,
  canRefundPayment,
  canReplayOutboxEvent,
  clampPageLimit,
  extractErrorMessage,
  extractHttpStatus,
  formatCents,
  formatRefundErrorMessage,
  generateIdempotencyKey,
  getOutboxEmptyMessage,
  isAdminAuthErrorStatus,
  isValidUuid,
} = adminClient;

const { OutboxController } = outboxControllerMod;
const { RefundController } = refundControllerMod;

describe('AdminApiKeyStore (in-memory only)', () => {
  it('starts empty and trims keys on set', () => {
    const store = new AdminApiKeyStore();
    assert.equal(store.hasKey(), false);
    assert.equal(store.get(), '');

    store.set('  super-secret-key  ');
    assert.equal(store.hasKey(), true);
    assert.equal(store.get(), 'super-secret-key');
  });

  it('clears stored key and treats whitespace/nullish as empty', () => {
    const store = new AdminApiKeyStore();
    store.set('key-123');
    store.clear();
    assert.equal(store.hasKey(), false);
    assert.equal(store.get(), '');

    store.set('   ');
    assert.equal(store.hasKey(), false);
    store.set(null);
    assert.equal(store.hasKey(), false);
    store.set(undefined);
    assert.equal(store.hasKey(), false);
  });

  it('never touches browser localStorage or sessionStorage', () => {
    const originalLocal = globalThis.localStorage;
    const originalSession = globalThis.sessionStorage;
    const storageCalls = [];
    const trapStorage = {
      setItem: (...args) => storageCalls.push(['setItem', ...args]),
      getItem: (...args) => storageCalls.push(['getItem', ...args]),
      removeItem: (...args) => storageCalls.push(['removeItem', ...args]),
    };
    Object.defineProperty(globalThis, 'localStorage', { value: trapStorage, configurable: true });
    Object.defineProperty(globalThis, 'sessionStorage', { value: trapStorage, configurable: true });

    try {
      const store = new AdminApiKeyStore();
      store.set('session-only-key');
      assert.equal(store.get(), 'session-only-key');
      store.clear();
      assert.deepEqual(storageCalls, []);
    } finally {
      Object.defineProperty(globalThis, 'localStorage', { value: originalLocal, configurable: true });
      Object.defineProperty(globalThis, 'sessionStorage', { value: originalSession, configurable: true });
    }
  });
});

describe('buildAdminHeaders', () => {
  it('omits header when key is empty or blank', () => {
    assert.deepEqual(buildAdminHeaders(''), {});
    assert.deepEqual(buildAdminHeaders('   '), {});
    assert.deepEqual(buildAdminHeaders(null), {});
    assert.deepEqual(buildAdminHeaders(undefined), {});
  });

  it('sets trimmed X-Admin-Api-Key header when configured', () => {
    assert.deepEqual(buildAdminHeaders('  prod-key-42 '), {
      [ADMIN_API_KEY_HEADER]: 'prod-key-42',
    });
  });
});

describe('URL builders', () => {
  it('normalizes trailing slashes and encodes path parameters', () => {
    const base = 'http://localhost:8080///';
    assert.equal(buildAccountsUrl(base), 'http://localhost:8080/api/v1/accounts');
    assert.equal(buildAuditUrl(base), 'http://localhost:8080/api/v1/audit');
    assert.equal(
      buildAuditUrl(base, { limit: DEFAULT_AUDIT_LIMIT }),
      `http://localhost:8080/api/v1/audit?limit=${DEFAULT_AUDIT_LIMIT}`,
    );
    assert.equal(
      buildAuditUrl(base, { limit: 999, actor: ' admin:api-key:ops ', action: ' BLOCK ' }),
      'http://localhost:8080/api/v1/audit?limit=200&actor=admin%3Aapi-key%3Aops&action=BLOCK',
    );
    assert.equal(
      buildAuditUrl(base, { limit: -5, actor: '   ', action: '' }),
      'http://localhost:8080/api/v1/audit?limit=1',
    );
    assert.equal(buildReconcileUrl(base), 'http://localhost:8080/api/v1/admin/reconcile');
    assert.equal(
      buildAccountStatusUrl(base, ' 11111111-2222-3333-4444-555555555555 '),
      'http://localhost:8080/api/v1/accounts/11111111-2222-3333-4444-555555555555/status',
    );
    assert.equal(
      buildOutboxReplayUrl(base, 'id/with space'),
      'http://localhost:8080/api/v1/admin/outbox/id%2Fwith%20space/replay',
    );
    assert.equal(
      buildOutboxListUrl(base),
      `http://localhost:8080/api/v1/admin/outbox?status=DEAD_LETTER&limit=${DEFAULT_OUTBOX_LIMIT}`,
    );
    assert.equal(
      buildOutboxListUrl(base, 'FAILED', 25),
      'http://localhost:8080/api/v1/admin/outbox?status=FAILED&limit=25',
    );
    assert.equal(
      buildOutboxListUrl(base, 'ALL', 999),
      'http://localhost:8080/api/v1/admin/outbox?limit=200',
    );
    assert.equal(
      buildOutboxListUrl(base, 'PENDING', -3),
      'http://localhost:8080/api/v1/admin/outbox?status=PENDING&limit=1',
    );
  });
});

describe('OutboxController (listing, filter, empty state, and replay flow)', () => {
  const sampleDlq = {
    id: '11111111-2222-3333-4444-555555555555',
    aggregateType: 'payment',
    aggregateId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',
    eventType: 'payment.completed',
    status: 'DEAD_LETTER',
    attempts: 5,
    maxAttempts: 5,
    nextAttemptAtIso: '2026-05-01T10:00:00Z',
    lastError: '502 Bad Gateway',
    createdAtIso: '2026-05-01T09:50:00Z',
    updatedAtIso: '2026-05-01T10:00:00Z',
  };

  const samplePending = {
    ...sampleDlq,
    id: '22222222-3333-4444-5555-666666666666',
    status: 'PENDING',
    attempts: 0,
    lastError: null,
  };

  it('exposes real status filter options and empty messages', () => {
    assert.deepEqual(OUTBOX_STATUS_OPTIONS, ['DEAD_LETTER', 'FAILED', 'PENDING', 'SENT', 'ALL']);
    assert.equal(canReplayOutboxEvent(sampleDlq), true);
    assert.equal(canReplayOutboxEvent(samplePending), false);
    assert.equal(getOutboxEmptyMessage('DEAD_LETTER'), 'No outbox events with status DEAD_LETTER.');
    assert.equal(getOutboxEmptyMessage('ALL'), 'No outbox events found.');
  });

  it('loads DEAD_LETTER events by default and supports changing status filter to empty state', async () => {
    const calls = [];
    const controller = new OutboxController({
      async listOutbox(status, limit) {
        calls.push([status, limit]);
        return status === 'DEAD_LETTER'
          ? { events: [sampleDlq], statusFilter: status, limit }
          : { events: [], statusFilter: status, limit };
      },
      async replayOutboxEvent() {
        throw new Error('should not replay');
      },
      refreshReconcile() {},
      refreshAudit() {},
    });

    await controller.load();
    assert.equal(controller.hasLoaded, true);
    assert.equal(controller.loading, false);
    assert.equal(controller.events.length, 1);
    assert.deepEqual(calls, [['DEAD_LETTER', DEFAULT_OUTBOX_LIMIT]]);

    await controller.setFilter('FAILED');
    assert.equal(controller.statusFilter, 'FAILED');
    assert.deepEqual(controller.events, []);
    assert.equal(controller.error, '');
    assert.deepEqual(calls, [
      ['DEAD_LETTER', DEFAULT_OUTBOX_LIMIT],
      ['FAILED', DEFAULT_OUTBOX_LIMIT],
    ]);
  });

  it('surfaces error message cleanly when listOutbox fails', async () => {
    const controller = new OutboxController({
      async listOutbox() {
        throw { status: 401, error: { error: 'Missing X-Admin-Api-Key header' } };
      },
      async replayOutboxEvent() {
        throw new Error('should not replay');
      },
      refreshReconcile() {},
      refreshAudit() {},
    });

    await controller.load();
    assert.equal(controller.loading, false);
    assert.equal(controller.error, 'HTTP 401: Missing X-Admin-Api-Key header');
  });

  it('replays DEAD_LETTER row, refreshes list, reconcile, and audit, and ignores non-DLQ rows', async () => {
    const listCalls = [];
    const replayCalls = [];
    let reconcileRefreshes = 0;
    let auditRefreshes = 0;

    const controller = new OutboxController({
      async listOutbox(status, limit) {
        listCalls.push([status, limit]);
        const events = replayCalls.length === 0 ? [sampleDlq] : [];
        return { events, statusFilter: status, limit };
      },
      async replayOutboxEvent(id) {
        replayCalls.push(id);
        return {
          ...sampleDlq,
          id,
          payload: '{}',
          status: 'PENDING',
          attempts: 0,
          lastError: null,
        };
      },
      refreshReconcile() {
        reconcileRefreshes += 1;
      },
      refreshAudit() {
        auditRefreshes += 1;
      },
    });

    await controller.load();
    await controller.replayRow(samplePending);
    assert.deepEqual(replayCalls, []);

    await controller.replayRow(sampleDlq);
    assert.deepEqual(replayCalls, [sampleDlq.id]);
    assert.equal(controller.replayingId, null);
    assert.equal(controller.replayedEvent?.status, 'PENDING');
    assert.equal(reconcileRefreshes, 1);
    assert.equal(auditRefreshes, 1);
    assert.equal(listCalls.length, 2);
    assert.deepEqual(controller.events, []);
  });

  it('preserves existing list and sets replayError when replay fails', async () => {
    let reconcileRefreshes = 0;
    const controller = new OutboxController({
      async listOutbox(status, limit) {
        return { events: [sampleDlq], statusFilter: status, limit };
      },
      async replayOutboxEvent() {
        throw { status: 409, error: { error: 'Event is no longer DEAD_LETTER' } };
      },
      refreshReconcile() {
        reconcileRefreshes += 1;
      },
      refreshAudit() {},
    });

    await controller.load();
    await controller.replayRow(sampleDlq);
    assert.equal(controller.replayingId, null);
    assert.equal(controller.replayError, 'HTTP 409: Event is no longer DEAD_LETTER');
    assert.equal(reconcileRefreshes, 0);
    assert.equal(controller.events.length, 1);
  });
});

describe('audit helpers (auth gating and limit clamping)', () => {
  it('clamps page limits safely within bounds', () => {
    assert.equal(clampPageLimit(undefined, 50, 200), 50);
    assert.equal(clampPageLimit(0, 50, 200), 50);
    assert.equal(clampPageLimit(Number.NaN, 50, 200), 50);
    assert.equal(clampPageLimit(-10, 50, 200), 1);
    assert.equal(clampPageLimit(250, 50, 200), 200);
    assert.equal(clampPageLimit(25.9, 50, 200), 25);
  });

  it('classifies admin auth error statuses and extracts HTTP status safely', () => {
    assert.equal(isAdminAuthErrorStatus(401), true);
    assert.equal(isAdminAuthErrorStatus(403), true);
    assert.equal(isAdminAuthErrorStatus(503), true);
    assert.equal(isAdminAuthErrorStatus(400), false);
    assert.equal(isAdminAuthErrorStatus(500), false);
    assert.equal(isAdminAuthErrorStatus(null), false);
    assert.equal(extractHttpStatus({ status: 401 }), 401);
    assert.equal(extractHttpStatus({ status: '401' }), null);
    assert.equal(extractHttpStatus(null), null);
  });
});

describe('isValidUuid', () => {
  it('accepts canonical UUIDs and rejects malformed values', () => {
    assert.equal(isValidUuid('11111111-2222-3333-4444-555555555555'), true);
    assert.equal(isValidUuid('  AAAAAAAA-bbbb-CCCC-dddd-EEEEEEEEEEEE  '), true);
    assert.equal(isValidUuid('not-a-uuid'), false);
    assert.equal(isValidUuid(''), false);
    assert.equal(isValidUuid(null), false);
  });
});

describe('formatCents', () => {
  it('formats BRL with R$ prefix and other currencies by code', () => {
    assert.equal(formatCents(0), 'R$ 0.00');
    assert.equal(formatCents(12550), 'R$ 125.50');
    assert.equal(formatCents(-500), 'R$ -5.00');
    assert.equal(formatCents(9900, 'USD'), 'USD 99.00');
  });
});

describe('extractErrorMessage', () => {
  it('prefers backend ApiError payloads with HTTP status', () => {
    const err = {
      status: 401,
      error: { error: 'Missing X-Admin-Api-Key header' },
      message: 'Http failure response',
    };
    assert.equal(
      extractErrorMessage(err, 'Fallback'),
      'HTTP 401: Missing X-Admin-Api-Key header',
    );
  });

  it('handles body error without status, error message, and unknown values', () => {
    assert.equal(extractErrorMessage({ error: { error: 'Invalid key' } }, 'Fallback'), 'Invalid key');
    assert.equal(extractErrorMessage({ message: 'Network down' }, 'Fallback'), 'Network down');
    assert.equal(extractErrorMessage({}, 'Fallback'), 'Fallback');
    assert.equal(extractErrorMessage(null, 'Fallback'), 'Fallback');
  });
});

describe('Refund URL/header helpers and idempotency key generation', () => {
  it('builds payment lookup/refund URLs and refund headers with Idempotency-Key', () => {
    const base = 'http://localhost:8080///';
    assert.equal(
      buildPaymentLookupUrl(base, ' 11111111-2222-3333-4444-555555555555 '),
      'http://localhost:8080/api/v1/payments/11111111-2222-3333-4444-555555555555',
    );
    assert.equal(
      buildPaymentRefundUrl(base, 'id/with space'),
      'http://localhost:8080/api/v1/payments/id%2Fwith%20space/refund',
    );
    assert.deepEqual(buildRefundHeaders('  admin-key  ', '  idem-key-1  '), {
      [ADMIN_API_KEY_HEADER]: 'admin-key',
      [IDEMPOTENCY_KEY_HEADER]: 'idem-key-1',
    });
    assert.deepEqual(buildRefundHeaders('', 'idem-key-2'), {
      [IDEMPOTENCY_KEY_HEADER]: 'idem-key-2',
    });
  });

  it('generates non-empty idempotency keys using crypto.randomUUID with fallback', () => {
    const generated = generateIdempotencyKey();
    assert.equal(typeof generated, 'string');
    assert.ok(generated.length >= 16);

    const originalCrypto = globalThis.crypto;
    Object.defineProperty(globalThis, 'crypto', { value: undefined, configurable: true });
    try {
      const fallback = generateIdempotencyKey();
      assert.ok(fallback.startsWith('refund-'));
      assert.ok(fallback.length > 10);
    } finally {
      Object.defineProperty(globalThis, 'crypto', { value: originalCrypto, configurable: true });
    }
  });

  it('checks refund eligibility and formats bare 401/403/404/409/503 statuses cleanly', () => {
    assert.equal(canRefundPayment({ type: 'DEBIT', status: 'COMPLETED' }), true);
    assert.equal(canRefundPayment({ type: 'DEBIT', status: 'REFUNDED' }), false);
    assert.equal(canRefundPayment({ type: 'CREDIT', status: 'COMPLETED' }), false);
    assert.equal(canRefundPayment(null), false);

    assert.equal(formatRefundErrorMessage({ status: 401 }, 'Fallback'), 'HTTP 401: Missing X-Admin-Api-Key header.');
    assert.equal(formatRefundErrorMessage({ status: 403 }, 'Fallback'), 'HTTP 403: Invalid X-Admin-Api-Key header.');
    assert.equal(formatRefundErrorMessage({ status: 404 }, 'Fallback'), 'HTTP 404: Payment not found.');
    assert.match(formatRefundErrorMessage({ status: 409 }, 'Fallback'), /^HTTP 409:/);
    assert.match(formatRefundErrorMessage({ status: 503 }, 'Fallback'), /^HTTP 503:/);
    assert.equal(
      formatRefundErrorMessage({ status: 409, error: { error: 'Payment has already been refunded' } }, 'Fallback'),
      'HTTP 409: Payment has already been refunded',
    );
  });
});

describe('RefundController (lookup, confirmation guard, happy path, REFUNDED guard, and 409)', () => {
  const samplePayment = {
    id: '11111111-2222-3333-4444-555555555555',
    accountId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee',
    type: 'DEBIT',
    amountCents: 3500,
    status: 'COMPLETED',
    counterparty: 'Coffee Shop',
    createdAt: '2026-05-01T12:00:00Z',
  };

  it('validates UUID before lookup and displays lookup errors for 401/403/404/503', async () => {
    let lookupCalls = 0;
    const controller = new RefundController({
      async lookupPayment() {
        lookupCalls += 1;
        throw { status: 404, error: { error: 'Payment not found' } };
      },
      async refundPayment() {
        throw new Error('should not refund');
      },
      confirmRefund: () => true,
      refreshAfterRefund() {},
    });

    controller.paymentIdInput = 'bad-id';
    await controller.lookup();
    assert.equal(lookupCalls, 0);
    assert.equal(controller.lookupError, 'Enter a valid payment UUID.');

    controller.paymentIdInput = `  ${samplePayment.id}  `;
    await controller.lookup();
    assert.equal(lookupCalls, 1);
    assert.equal(controller.payment, null);
    assert.equal(controller.lookupError, 'HTTP 404: Payment not found');
  });

  it('enforces confirmation guard before calling refundPayment', async () => {
    let confirmCalls = 0;
    let refundCalls = 0;
    const controller = new RefundController({
      async lookupPayment() {
        return samplePayment;
      },
      async refundPayment() {
        refundCalls += 1;
        throw new Error('should not run when unconfirmed');
      },
      confirmRefund: () => {
        confirmCalls += 1;
        return false;
      },
      refreshAfterRefund() {},
    });

    controller.paymentIdInput = samplePayment.id;
    await controller.lookup();
    await controller.submitRefund();

    assert.equal(confirmCalls, 1);
    assert.equal(refundCalls, 0);
    assert.equal(controller.confirmCancelled, true);
    assert.equal(controller.payment?.status, 'COMPLETED');
  });

  it('submits refund with generated idempotency key, flips status to REFUNDED, and triggers refresh', async () => {
    const refundCalls = [];
    let refreshes = 0;
    const controller = new RefundController({
      async lookupPayment() {
        return samplePayment;
      },
      async refundPayment(id, idempotencyKey, reason) {
        refundCalls.push({ id, idempotencyKey, reason });
        return {
          paymentId: id,
          refundJournalEntryId: '99999999-2222-3333-4444-555555555555',
          accountId: samplePayment.accountId,
          amountCents: samplePayment.amountCents,
          newBalanceCents: 10000,
          status: 'REFUNDED',
        };
      },
      confirmRefund: () => true,
      refreshAfterRefund() {
        refreshes += 1;
      },
      generateIdempotencyKey: () => 'fixed-idem-key-123',
    });

    controller.paymentIdInput = samplePayment.id;
    controller.reasonInput = '  Duplicate charge  ';
    await controller.lookup();
    assert.equal(controller.canRefund, true);

    await controller.submitRefund();
    assert.deepEqual(refundCalls, [
      { id: samplePayment.id, idempotencyKey: 'fixed-idem-key-123', reason: 'Duplicate charge' },
    ]);
    assert.equal(controller.lastIdempotencyKey, 'fixed-idem-key-123');
    assert.equal(controller.payment?.status, 'REFUNDED');
    assert.equal(controller.canRefund, false);
    assert.equal(controller.reasonInput, '');
    assert.equal(refreshes, 1);
  });

  it('blocks refund submission for already REFUNDED payment without prompting or calling API', async () => {
    let confirmCalls = 0;
    let refundCalls = 0;
    const controller = new RefundController({
      async lookupPayment() {
        return { ...samplePayment, status: 'REFUNDED' };
      },
      async refundPayment() {
        refundCalls += 1;
        throw new Error('should not refund');
      },
      confirmRefund: () => {
        confirmCalls += 1;
        return true;
      },
      refreshAfterRefund() {},
    });

    controller.paymentIdInput = samplePayment.id;
    await controller.lookup();
    assert.equal(controller.canRefund, false);

    await controller.submitRefund();
    assert.equal(confirmCalls, 0);
    assert.equal(refundCalls, 0);
    assert.equal(controller.refundError, 'Payment has already been refunded.');
  });

  it('handles 409 conflict cleanly without flipping local status or refreshing', async () => {
    let refreshes = 0;
    const controller = new RefundController({
      async lookupPayment() {
        return samplePayment;
      },
      async refundPayment() {
        throw { status: 409, error: { error: 'Payment has already been refunded' } };
      },
      confirmRefund: () => true,
      refreshAfterRefund() {
        refreshes += 1;
      },
      generateIdempotencyKey: () => 'conflict-idem-key',
    });

    controller.paymentIdInput = samplePayment.id;
    await controller.lookup();
    await controller.submitRefund();

    assert.equal(controller.refunding, false);
    assert.equal(controller.refundResult, null);
    assert.equal(controller.refundError, 'HTTP 409: Payment has already been refunded');
    assert.equal(controller.payment?.status, 'COMPLETED');
    assert.equal(refreshes, 0);
  });
});
