import { Injectable } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';
import { environment } from '../environments/environment';

export interface Account {
  id: string;
  ownerName: string;
  email: string;
  balanceCents: number;
  currency: string;
  status: string;
}

export interface AuditEvent {
  id: string;
  actor: string;
  action: string;
  entityType: string;
  entityId: string | null;
  createdAtIso: string;
}

@Injectable({ providedIn: 'root' })
export class ApiService {
  private base = environment.apiBaseUrl;

  constructor(private http: HttpClient) {}

  listAccounts(): Observable<Account[]> {
    return this.http.get<Account[]>(`${this.base}/api/v1/accounts`);
  }

  setBlocked(id: string, blocked: boolean): Observable<void> {
    return this.http.patch<void>(`${this.base}/api/v1/accounts/${id}/status`, { blocked });
  }

  listAudit(): Observable<AuditEvent[]> {
    return this.http.get<AuditEvent[]>(`${this.base}/api/v1/audit`);
  }
}
