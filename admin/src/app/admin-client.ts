import type { OutboxEventStatus, OutboxStatusFilter } from './models';

export const ADMIN_API_KEY_HEADER = 'X-Admin-Api-Key';
export const DEFAULT_OUTBOX_LIMIT = 50;
export const MAX_OUTBOX_LIMIT = 200;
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

export function buildAuditUrl(baseUrl: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/audit`;
}

export function buildReconcileUrl(baseUrl: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/reconcile`;
}

export function buildOutboxListUrl(
  baseUrl: string,
  status: OutboxStatusFilter = 'DEAD_LETTER',
  limit: number = DEFAULT_OUTBOX_LIMIT,
): string {
  const safeLimit = Math.min(MAX_OUTBOX_LIMIT, Math.max(1, Math.trunc(limit) || DEFAULT_OUTBOX_LIMIT));
  const params = new URLSearchParams();
  if (status !== 'ALL') {
    params.set('status', status);
  }
  params.set('limit', String(safeLimit));
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/outbox?${params.toString()}`;
}

export function buildOutboxReplayUrl(baseUrl: string, eventId: string): string {
  return `${normalizeBaseUrl(baseUrl)}/api/v1/admin/outbox/${encodeURIComponent(eventId.trim())}/replay`;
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
