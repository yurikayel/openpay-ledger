import { Injectable } from '@angular/core';
import { HttpClient, HttpHeaders } from '@angular/common/http';
import { Observable } from 'rxjs';
import { environment } from '../environments/environment';
import {
  AdminApiKeyStore,
  buildAccountStatusUrl,
  buildAccountsUrl,
  buildAdminHeaders,
  buildAuditUrl,
  buildOutboxReplayUrl,
  buildReconcileUrl,
} from './admin-client';
import type {
  Account,
  AccountDiscrepancy,
  AuditEvent,
  OutboxEvent,
  OutboxEventStatus,
  ReconciliationReport,
} from './models';

export type {
  Account,
  AccountDiscrepancy,
  AuditEvent,
  OutboxEvent,
  OutboxEventStatus,
  ReconciliationReport,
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

  listAudit(): Observable<AuditEvent[]> {
    return this.http.get<AuditEvent[]>(buildAuditUrl(this.base));
  }

  reconcile(): Observable<ReconciliationReport> {
    return this.http.get<ReconciliationReport>(
      buildReconcileUrl(this.base),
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

  private adminHeaders(): HttpHeaders {
    return new HttpHeaders(buildAdminHeaders(this.apiKeys.get()));
  }
}
