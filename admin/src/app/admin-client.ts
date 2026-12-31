import type {
  AuditQueryOptions,
  BffCacheStatus,
  OutboxEventStatus,
  OutboxStatusFilter,
} from './models';

export const ADMIN_API_KEY_HEADER = 'X-Admin-Api-Key';
export const IDEMPOTENCY_KEY_HEADER = 'Idempotency-Key';
export const DEFAULT_AUDIT_LIMIT = 50;
export const MAX_AUDIT_LIMIT = 200;
export const DEFAULT_OUTBOX_LIMIT = 50;
export const MAX_OUTBOX_LIMIT = 200;
export const DEFAULT_BFF_OVERVIEW_LIMIT = 10;
export const MAX_BFF_OVERVIEW_LIMIT = 50;
export const OUTBOX_STATUS_OPTIONS: readonly OutboxStatusFilter[] = [
  'DEAD_LETTER',
  'FAILED',
  'PENDING',
  'SENT',
  'ALL',
];

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * Holds the optional admin API key strictly in memory for the current tab session.
 * Never persists credentials to localStorage, sessionStorage, or cookies.
 */
export class AdminApiKeyStore {
  private apiKey = '';

  get(): string {
    return this.apiKey;
  }

  set(key: string | null | undefined): void {
    this.apiKey = (key ?? '').trim();
  }

  clear(): void {
    this.apiKey = '';
  }

  hasKey(): boolean {
    return this.apiKey.length > 0;
  }
}

export function normalizeBaseUrl(baseUrl: string): string {
  return baseUrl.trim().replace(/\/+$/, '');
}

export function buildAdminHeaders(apiKey: string | null | undefined): Record<string, string> {
  const trimmed = (apiKey ?? '').trim();
  if (!trimmed) {
    return {};
  }
  return { [ADMIN_API_KEY_HEADER]: trimmed };
}

export function buildAccountsUrl(baseUrl: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/accounts`;
}

export function buildAccountStatusUrl(baseUrl: string, accountId: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/accounts/${encodeURIComponent(accountId.trim())}/status`;
}

export function clampPageLimit(
  limit: number | undefined,
  defaultLimit: number,
  maxLimit: number,
): number {
  const truncated = limit === undefined ? defaultLimit : Math.trunc(limit);
  const resolved = Number.isFinite(truncated) && truncated !== 0 ? truncated : defaultLimit;
  return Math.min(maxLimit, Math.max(1, resolved));
}

export function isAdminAuthErrorStatus(status: unknown): boolean {
  return status === 401 || status === 403 || status === 503;
}

export function extractHttpStatus(err: unknown): number | null {
  if (typeof err !== 'object' || err === null) {
    return null;
  }
  const status = (err as { status?: unknown }).status;
  return typeof status === 'number' ? status : null;
}

export function buildAuditUrl(baseUrl: string, options: AuditQueryOptions = {}): string {
  const params = new URLSearchParams();
  if (options.limit !== undefined) {
    params.set('limit', String(clampPageLimit(options.limit, DEFAULT_AUDIT_LIMIT, MAX_AUDIT_LIMIT)));
  }
  const actor = options.actor?.trim();
  if (actor) {
    params.set('actor', actor);
  }
  const action = options.action?.trim();
  if (action) {
    params.set('action', action);
  }
  const query = params.toString();
  const path = `${normalizeBaseUrl(baseUrl)}/api/v1/audit`;
  return query ? `${path}?${query}` : path;
}

export function buildReconcileUrl(baseUrl: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/reconcile`;
}

export function clampPageOffset(offset: number | undefined): number {
  if (offset === undefined) {
    return 0;
  }
  const truncated = Math.trunc(offset);
  if (!Number.isFinite(truncated) || truncated <= 0) {
    return 0;
  }
  return truncated;
}

export function buildOutboxListUrl(
  baseUrl: string,
  status: OutboxStatusFilter = 'DEAD_LETTER',
  limit: number = DEFAULT_OUTBOX_LIMIT,
  offset: number = 0,
): string {
  const safeLimit = clampPageLimit(limit, DEFAULT_OUTBOX_LIMIT, MAX_OUTBOX_LIMIT);
  const safeOffset = clampPageOffset(offset);
  const params = new URLSearchParams();
  if (status !== 'ALL') {
    params.set('status', status);
  }
  params.set('limit', String(safeLimit));
  if (safeOffset > 0) {
    params.set('offset', String(safeOffset));
  }
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/outbox?${params.toString()}`;
}

export function buildOutboxReplayUrl(baseUrl: string, eventId: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/outbox/${encodeURIComponent(eventId.trim())}/replay`;
}

export function buildPaymentLookupUrl(baseUrl: string, paymentId: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/payments/${encodeURIComponent(paymentId.trim())}`;
}

export function buildPaymentRefundUrl(baseUrl: string, paymentId: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/payments/${encodeURIComponent(paymentId.trim())}/refund`;
}

export function buildBffOverviewUrl(
  baseUrl: string,
  accountId: string,
  limit?: number,
): string {
  const path = `${normalizeBaseUrl(baseUrl)}/api/v1/bff/accounts/${encodeURIComponent(accountId.trim())}/overview`;
  if (limit === undefined) {
    return path;
  }
  const safeLimit = clampPageLimit(limit, DEFAULT_BFF_OVERVIEW_LIMIT, MAX_BFF_OVERVIEW_LIMIT);
  return `${path}?limit=${safeLimit}`;
}

export function parseCacheStatusHeader(value: string | null | undefined): BffCacheStatus {
  const normalized = (value ?? '').trim().toUpperCase();
  if (normalized === 'HIT' || normalized === 'MISS') {
    return normalized;
  }
  return 'UNKNOWN';
}

export function buildRefundHeaders(
  apiKey: string | null | undefined,
  idempotencyKey: string,
): Record<string, string> {
  const headers = buildAdminHeaders(apiKey);
  const trimmedKey = idempotencyKey.trim();
  if (trimmedKey) {
    headers[IDEMPOTENCY_KEY_HEADER] = trimmedKey;
  }
  return headers;
}

export function canRefundPayment(
  payment: { type: string; status: string } | null | undefined,
): boolean {
  return Boolean(payment && payment.type === 'DEBIT' && payment.status === 'COMPLETED');
}

export function generateIdempotencyKey(): string {
  const cryptoRef = (globalThis as { crypto?: { randomUUID?: () => string; getRandomValues?: (arr: Uint8Array) => Uint8Array } }).crypto;
  if (cryptoRef && typeof cryptoRef.randomUUID === 'function') {
    return cryptoRef.randomUUID();
  }
  if (cryptoRef && typeof cryptoRef.getRandomValues === 'function') {
    const bytes = new Uint8Array(16);
    cryptoRef.getRandomValues(bytes);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
  }
  return `refund-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
}

const ADMIN_HTTP_FALLBACK_MESSAGES: Readonly<Record<number, string>> = {
  401: 'HTTP 401: Missing X-Admin-Api-Key header.',
  403: 'HTTP 403: Invalid X-Admin-Api-Key header.',
  404: 'HTTP 404: Payment not found.',
  409: 'HTTP 409: Refund conflict (payment already refunded or not refundable).',
  503: 'HTTP 503: Admin authentication is not configured (fail-closed).',
};

const BFF_HTTP_FALLBACK_MESSAGES: Readonly<Record<number, string>> = {
  400: 'HTTP 400: Invalid account ID or query parameter.',
  404: 'HTTP 404: Account not found.',
};

function formatHttpFallbackError(
  err: unknown,
  fallback: string,
  fallbackMessages: Readonly<Record<number, string>>,
): string {
  const detailed = extractErrorMessage(err, '');
  if (detailed.startsWith('HTTP ')) {
    return detailed;
  }
  const status = extractHttpStatus(err);
  if (status !== null && status in fallbackMessages) {
    return fallbackMessages[status];
  }
  return detailed || fallback;
}

export function formatRefundErrorMessage(err: unknown, fallback: string): string {
  return formatHttpFallbackError(err, fallback, ADMIN_HTTP_FALLBACK_MESSAGES);
}

export function formatBffErrorMessage(err: unknown, fallback: string): string {
  return formatHttpFallbackError(err, fallback, BFF_HTTP_FALLBACK_MESSAGES);
}

export function formatCompactTimestamp(iso: string | null | undefined): string {
  const trimmed = (iso ?? '').trim();
  if (!trimmed) {
    return '—';
  }
  const match = /^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})/.exec(trimmed);
  return match ? `${match[1]} ${match[2]}` : trimmed;
}

export function canReplayOutboxEvent(event: { status: OutboxEventStatus }): boolean {
  return event.status === 'DEAD_LETTER';
}

export function getOutboxEmptyMessage(status: OutboxStatusFilter): string {
  return status === 'ALL'
    ? 'No outbox events found.'
    : `No outbox events with status ${status}.`;
}

export function isValidUuid(value: string | null | undefined): boolean {
  return UUID_PATTERN.test((value ?? '').trim());
}

export function formatCents(cents: number, currency = 'BRL'): string {
  const prefix = currency === 'BRL' ? 'R$' : currency;
  return `${prefix} ${(cents / 100).toFixed(2)}`;
}

export function extractErrorMessage(err: unknown, fallback: string): string {
  if (typeof err === 'object' && err !== null) {
    const candidate = err as { status?: unknown; error?: unknown; message?: unknown };
    const bodyError = extractBodyError(candidate.error);
    if (bodyError) {
      return typeof candidate.status === 'number' && candidate.status > 0
        ? `HTTP ${candidate.status}: ${bodyError}`
        : bodyError;
    }
    if (typeof candidate.message === 'string' && candidate.message.trim().length > 0) {
      return candidate.message;
    }
  }
  return fallback;
}

function extractBodyError(body: unknown): string | null {
  if (typeof body !== 'object' || body === null) {
    return null;
  }
  const errorField = (body as { error?: unknown }).error;
  if (typeof errorField === 'string' && errorField.trim().length > 0) {
    return errorField.trim();
  }
  return null;
}
