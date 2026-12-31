import { Injectable } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { Observable, map } from 'rxjs';
import { environment } from '../environments/environment';
import {
  AdminApiKeyStore,
  DEFAULT_BFF_OVERVIEW_LIMIT,
  DEFAULT_OUTBOX_LIMIT,
  buildAccountStatusUrl,
  buildAccountsUrl,
  buildAdminHeaders,
  buildAuditUrl,
  buildBffOverviewUrl,
  buildOutboxListUrl,
  buildOutboxReplayUrl,
  buildPaymentLookupUrl,
  buildPaymentRefundUrl,
  buildReconcileUrl,
  buildRefundHeaders,
  parseCacheStatusHeader,
} from './admin-client';
import type {
  Account,
  AccountDiscrepancy,
  AccountJournalTotals,
  AccountOutboxSummary,
  AccountOverview,
  AuditEvent,
  AuditQueryOptions,
  BffCacheStatus,
  BffDegradedSection,
  BffOverviewResponse,
  OutboxEvent,
  OutboxEventList,
  OutboxEventStatus,
  OutboxEventSummary,
  OutboxStatusFilter,
  PaymentSummary,
  ReconciliationReport,
  RefundRequest,
  RefundResult,
  TransactionSummary,
} from './models';

export type {
  Account,
  AccountDiscrepancy,
  AccountJournalTotals,
  AccountOutboxSummary,
  AccountOverview,
  AuditEvent,
  AuditQueryOptions,
  BffCacheStatus,
  BffDegradedSection,
  BffOverviewResponse,
  OutboxEvent,
  OutboxEventList,
  OutboxEventStatus,
  OutboxEventSummary,
  OutboxStatusFilter,
  PaymentSummary,
  ReconciliationReport,
  RefundRequest,
  RefundResult,
  TransactionSummary,
};

@Injectable({ providedIn: 'root' })
export class ApiService {
  private readonly base = environment.apiBaseUrl;
  private readonly apiKeys = new AdminApiKeyStore();

  constructor(private http: HttpClient) {}

  setAdminApiKey(key: string | null | undefined): void {
    this.apiKeys.set(key);
  }

  getAdminApiKey(): string {
    return this.apiKeys.get();
  }

  hasAdminApiKey(): boolean {
    return this.apiKeys.hasKey();
  }

  clearAdminApiKey(): void {
    this.apiKeys.clear();
  }

  listAccounts(): Observable<Account[]> {
    return this.http.get<Account[]>(buildAccountsUrl(this.base));
  }

  getAccountOverview(
    accountId: string,
    limit: number = DEFAULT_BFF_OVERVIEW_LIMIT,
  ): Observable<BffOverviewResponse> {
    return this.http
      .get<AccountOverview>(buildBffOverviewUrl(this.base, accountId, limit), {
        observe: 'response',
      })
      .pipe(
        map((response) => ({
          overview: response.body as AccountOverview,
          cacheStatus: parseCacheStatusHeader(response.headers.get('X-Cache')),
        })),
      );
  }

  setBlocked(id: string, blocked: boolean): Observable<void> {
    return this.http.patch<void>(
      buildAccountStatusUrl(this.base, id),
      { blocked },
      { headers: this.adminHeaders() },
    );
  }

  listAudit(options: AuditQueryOptions = {}): Observable<AuditEvent[]> {
    return this.http.get<AuditEvent[]>(
      buildAuditUrl(this.base, options),
      { headers: this.adminHeaders() },
    );
  }

  reconcile(): Observable<ReconciliationReport> {
    return this.http.get<ReconciliationReport>(
      buildReconcileUrl(this.base),
      { headers: this.adminHeaders() },
    );
  }

  listOutbox(
    status: OutboxStatusFilter = 'DEAD_LETTER',
    limit: number = DEFAULT_OUTBOX_LIMIT,
    offset: number = 0,
  ): Observable<OutboxEventList> {
    return this.http.get<OutboxEventList>(
      buildOutboxListUrl(this.base, status, limit, offset),
      { headers: this.adminHeaders() },
    );
  }

  replayOutboxEvent(id: string): Observable<OutboxEvent> {
    return this.http.post<OutboxEvent>(
      buildOutboxReplayUrl(this.base, id),
      {},
      { headers: this.adminHeaders() },
    );
  }

  getPayment(paymentId: string): Observable<PaymentSummary> {
    return this.http.get<PaymentSummary>(
      buildPaymentLookupUrl(this.base, paymentId),
      { headers: this.adminHeaders() },
    );
  }

  refundPayment(
    paymentId: string,
    idempotencyKey: string,
    reason?: string,
  ): Observable<RefundResult> {
    const trimmedReason = reason?.trim();
    const body: RefundRequest = trimmedReason ? { reason: trimmedReason } : {};
    return this.http.post<RefundResult>(
      buildPaymentRefundUrl(this.base, paymentId),
      body,
      { headers: new HttpHeaders(buildRefundHeaders(this.apiKeys.get(), idempotencyKey)) },
    );
  }

  private adminHeaders(): HttpHeaders {
    return new HttpHeaders(buildAdminHeaders(this.apiKeys.get()));
  }
}
