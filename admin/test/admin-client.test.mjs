import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import adminClient from '../dist/out-tsc/spec/admin-client.js';

const {
  ADMIN_API_KEY_HEADER,
  AdminApiKeyStore,
  buildAccountStatusUrl,
  buildAccountsUrl,
  buildAdminHeaders,
  buildAuditUrl,
  buildOutboxReplayUrl,
  buildReconcileUrl,
  extractErrorMessage,
  formatCents,
  isValidUuid,
} = adminClient;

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
    assert.equal(buildReconcileUrl(base), 'http://localhost:8080/api/v1/admin/reconcile');
    assert.equal(
      buildAccountStatusUrl(base, ' 11111111-2222-3333-4444-555555555555 '),
      'http://localhost:8080/api/v1/accounts/11111111-2222-3333-4444-555555555555/status',
    );
    assert.equal(
      buildOutboxReplayUrl(base, 'id/with space'),
      'http://localhost:8080/api/v1/admin/outbox/id%2Fwith%20space/replay',
    );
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
