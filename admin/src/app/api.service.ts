import { Injectable } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { Observable } from 'rxjs';
import { environment } from '../environments/environment';
import {
  AdminApiKeyStore,
  DEFAULT_OUTBOX_LIMIT,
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
} from './admin-client';
import type {
  Account,
  AccountDiscrepancy,
  AuditEvent,
  AuditQueryOptions,
  OutboxEvent,
  OutboxEventList,
  OutboxEventStatus,
  OutboxEventSummary,
  OutboxStatusFilter,
  PaymentSummary,
  ReconciliationReport,
  RefundRequest,
  RefundResult,
} from './models';

export type {
  Account,
  AccountDiscrepancy,
  AuditEvent,
  AuditQueryOptions,
  OutboxEvent,
  OutboxEventList,
  OutboxEventStatus,
  OutboxEventSummary,
  OutboxStatusFilter,
  PaymentSummary,
  ReconciliationReport,
  RefundRequest,
  RefundResult,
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
  ): Observable<OutboxEventList> {
    return this.http.get<OutboxEventList>(
      buildOutboxListUrl(this.base, status, limit),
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
