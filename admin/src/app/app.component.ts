import { Component, OnInit, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { ApiService, Account, AuditEvent } from './api.service';

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [CommonModule],
  template: `
    <main>
      <h1>OpenPay Admin</h1>
      <p>Angular backoffice · accounts · audit trail</p>
      <p class="error" *ngIf="error">{{ error }}</p>
      <p *ngIf="loading">Loading…</p>

      <h2>Accounts</h2>
      <p *ngIf="!loading && accounts.length === 0">No accounts found.</p>
      <table *ngIf="accounts.length > 0">
        <thead>
          <tr><th>Owner</th><th>Email</th><th>Balance</th><th>Status</th><th></th></tr>
        </thead>
        <tbody>
          <tr *ngFor="let a of accounts">
            <td>{{ a.ownerName }}</td>
            <td>{{ a.email }}</td>
            <td>{{ format(a.balanceCents) }}</td>
            <td>{{ a.status }}</td>
            <td>
              <button (click)="toggle(a)" class="secondary" [disabled]="busyId === a.id">
                {{ a.status === 'ACTIVE' ? 'Block' : 'Unblock' }}
              </button>
            </td>
          </tr>
        </tbody>
      </table>

      <h2>Audit log</h2>
      <p *ngIf="!loading && audit.length === 0">No audit events yet.</p>
      <table *ngIf="audit.length > 0">
        <thead>
          <tr><th>When</th><th>Actor</th><th>Action</th><th>Entity</th></tr>
        </thead>
        <tbody>
          <tr *ngFor="let e of audit">
            <td>{{ e.createdAtIso }}</td>
            <td>{{ e.actor }}</td>
            <td>{{ e.action }}</td>
            <td>{{ e.entityType }} {{ e.entityId }}</td>
          </tr>
        </tbody>
      </table>
    </main>
  `,
})
export class AppComponent implements OnInit {
  private api = inject(ApiService);
  accounts: Account[] = [];
  audit: AuditEvent[] = [];
  error = '';
  loading = false;
  busyId: string | null = null;

  ngOnInit(): void {
    this.reload();
  }

  reload(): void {
    this.loading = true;
    this.error = '';
    this.api.listAccounts().subscribe({
      next: (a) => {
        this.accounts = a;
        this.loading = false;
      },
      error: (e) => {
        this.error = e.message ?? 'Failed to load accounts';
        this.loading = false;
      },
    });
    this.api.listAudit().subscribe({
      next: (a) => (this.audit = a),
      error: (e) => (this.error = e.message ?? 'Failed to load audit'),
    });
  }

  toggle(account: Account): void {
    const blocked = account.status === 'ACTIVE';
    const action = blocked ? 'block' : 'unblock';
    if (!confirm(`${action} account for ${account.ownerName}?`)) return;
    this.busyId = account.id;
    this.api.setBlocked(account.id, blocked).subscribe({
      next: () => {
        this.busyId = null;
        this.reload();
      },
      error: (e) => {
        this.busyId = null;
        this.error = e.message ?? 'Update failed';
      },
    });
  }

  format(cents: number): string {
    return `R$ ${(cents / 100).toFixed(2)}`;
  }
}
