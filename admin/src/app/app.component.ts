import { Component, OnInit, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import {
  Account,
  ApiService,
  AuditEvent,
  OutboxEvent,
  ReconciliationReport,
} from './api.service';
import { extractErrorMessage, formatCents, isValidUuid } from './admin-client';

@Component({
  selector: 'app-root',
  standalone: true,
  imports: [CommonModule],
  template: `
    <main>
      <header class="page-header">
        <div>
          <h1>OpenPay Admin</h1>
          <p class="muted">Angular backoffice · accounts · reconciliation · outbox DLQ · audit trail</p>
        </div>
        <button (click)="reload()" class="secondary" [disabled]="loading">Refresh</button>
      </header>

      <section class="panel">
        <div class="panel-header">
          <h2>Admin Session</h2>
          <span class="badge" [class.badge-ok]="hasApiKey" [class.badge-neutral]="!hasApiKey">
            {{ hasApiKey ? 'X-Admin-Api-Key set (in memory)' : 'No API key set' }}
          </span>
        </div>
        <p class="muted">
          Optional header <code>X-Admin-Api-Key</code> for protected endpoints. Stored only in memory for this tab session (never saved to browser storage).
        </p>
        <div class="controls-row">
          <input
            type="password"
            autocomplete="off"
            name="adminApiKey"
            placeholder="Enter X-Admin-Api-Key"
            [value]="apiKeyInput"
            (input)="onApiKeyInput($event)"
            (keydown.enter)="applyApiKey()"
          />
          <button (click)="applyApiKey()" [disabled]="!apiKeyInput.trim()">Apply Key</button>
          <button (click)="clearApiKey()" class="secondary" [disabled]="!hasApiKey && !apiKeyInput">
            Clear Key
          </button>
        </div>
      </section>

      <p class="error" *ngIf="error">{{ error }}</p>
      <p *ngIf="loading">Loading…</p>

      <section class="panel">
        <div class="panel-header">
          <h2>Reconciliation</h2>
          <button (click)="runReconcile()" [disabled]="reconciling">
            {{ reconciling ? 'Reconciling…' : 'Run Reconcile' }}
          </button>
        </div>
        <p class="error" *ngIf="reconcileError">{{ reconcileError }}</p>
        <div *ngIf="reconciliation as report" class="report-summary">
          <p>
            Status:
            <span class="badge" [class.badge-ok]="report.balanced" [class.badge-error]="!report.balanced">
              {{ report.balanced ? 'BALANCED' : 'DISCREPANCIES FOUND' }}
            </span>
          </p>
          <p class="muted">
            Checked accounts: {{ report.checkedAccounts }} ·
            Debits: {{ format(report.totalDebitCents) }} ·
            Credits: {{ format(report.totalCreditCents) }}
          </p>
          <p *ngIf="report.discrepancies.length === 0" class="muted">No account discrepancies detected.</p>
          <table *ngIf="report.discrepancies.length > 0">
            <thead>
              <tr><th>Account ID</th><th>Cached</th><th>Ledger</th><th>Delta</th></tr>
            </thead>
            <tbody>
              <tr *ngFor="let d of report.discrepancies">
                <td><code>{{ d.accountId }}</code></td>
                <td>{{ format(d.cachedBalanceCents) }}</td>
                <td>{{ format(d.ledgerBalanceCents) }}</td>
                <td>{{ format(d.deltaCents) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section class="panel">
        <h2>Replay Outbox DLQ</h2>
        <p class="muted">Requeue a <code>DEAD_LETTER</code> outbox event back to <code>PENDING</code> by UUID.</p>
        <div class="controls-row">
          <input
            type="text"
            autocomplete="off"
            name="replayEventId"
            placeholder="Outbox event UUID"
            [value]="replayEventId"
            (input)="onReplayEventIdInput($event)"
            (keydown.enter)="replayDlq()"
          />
          <button (click)="replayDlq()" [disabled]="replaying">
            {{ replaying ? 'Replaying…' : 'Replay DLQ' }}
          </button>
        </div>
        <p class="error" *ngIf="replayError">{{ replayError }}</p>
        <p class="success" *ngIf="replayedEvent as ev">
          Requeued <code>{{ ev.id }}</code> → <strong>{{ ev.status }}</strong> (attempts: {{ ev.attempts }}/{{ ev.maxAttempts }})
        </p>
      </section>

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
            <td>{{ format(a.balanceCents, a.currency) }}</td>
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

  apiKeyInput = '';
  reconciling = false;
  reconcileError = '';
  reconciliation: ReconciliationReport | null = null;

  replayEventId = '';
  replaying = false;
  replayError = '';
  replayedEvent: OutboxEvent | null = null;

  get hasApiKey(): boolean {
    return this.api.hasAdminApiKey();
  }

  ngOnInit(): void {
    this.reload();
  }

  onApiKeyInput(event: Event): void {
    this.apiKeyInput = (event.target as HTMLInputElement).value;
  }

  applyApiKey(): void {
    this.api.setAdminApiKey(this.apiKeyInput);
    this.apiKeyInput = '';
    this.error = '';
    this.reconcileError = '';
    this.replayError = '';
  }

  clearApiKey(): void {
    this.api.clearAdminApiKey();
    this.apiKeyInput = '';
  }

  onReplayEventIdInput(event: Event): void {
    this.replayEventId = (event.target as HTMLInputElement).value;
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
        this.error = extractErrorMessage(e, 'Failed to load accounts');
        this.loading = false;
      },
    });
    this.loadAudit();
  }

  loadAudit(): void {
    this.api.listAudit().subscribe({
      next: (a) => (this.audit = a),
      error: (e) => (this.error = extractErrorMessage(e, 'Failed to load audit')),
    });
  }

  runReconcile(): void {
    this.reconciling = true;
    this.reconcileError = '';
    this.api.reconcile().subscribe({
      next: (report) => {
        this.reconciliation = report;
        this.reconciling = false;
      },
      error: (e) => {
        this.reconcileError = extractErrorMessage(e, 'Reconciliation failed');
        this.reconciling = false;
      },
    });
  }

  replayDlq(): void {
    const trimmed = this.replayEventId.trim();
    this.replayError = '';
    this.replayedEvent = null;
    if (!isValidUuid(trimmed)) {
      this.replayError = 'Enter a valid outbox event UUID.';
      return;
    }
    this.replaying = true;
    this.api.replayOutboxEvent(trimmed).subscribe({
      next: (event) => {
        this.replayedEvent = event;
        this.replaying = false;
        this.loadAudit();
      },
      error: (e) => {
        this.replayError = extractErrorMessage(e, 'DLQ replay failed');
        this.replaying = false;
      },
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
        this.error = extractErrorMessage(e, 'Update failed');
      },
    });
  }

  format(cents: number, currency = 'BRL'): string {
    return formatCents(cents, currency);
  }
}
