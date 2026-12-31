import { Component, OnInit, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { firstValueFrom } from 'rxjs';
import {
  Account,
  ApiService,
  AuditEvent,
  OutboxEventSummary,
  OutboxStatusFilter,
  ReconciliationReport,
} from './api.service';
import {
  DEFAULT_AUDIT_LIMIT,
  OUTBOX_STATUS_OPTIONS,
  canReplayOutboxEvent,
  extractErrorMessage,
  extractHttpStatus,
  formatCents,
  formatCompactTimestamp,
  getOutboxEmptyMessage,
  isAdminAuthErrorStatus,
  isValidUuid,
} from './admin-client';
import { BffController } from './bff-controller';
import { OutboxController } from './outbox-controller';
import { RefundController } from './refund-controller';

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
        <div class="panel-header">
          <h2>Payment Lookup &amp; Refund</h2>
          <button
            *ngIf="refund.payment"
            (click)="refund.reset()"
            class="secondary"
            [disabled]="refund.refunding"
          >
            Clear
          </button>
        </div>
        <p class="muted">
          Look up a payment by UUID using <code>X-Admin-Api-Key</code> and issue an idempotent compensating refund.
          Each refund sends a freshly generated <code>Idempotency-Key</code> after explicit confirmation.
        </p>
        <div class="controls-row">
          <input
            type="text"
            autocomplete="off"
            name="refundPaymentId"
            placeholder="Payment UUID"
            [value]="refund.paymentIdInput"
            (input)="onRefundPaymentIdInput($event)"
            (keydown.enter)="refund.lookup()"
          />
          <button (click)="refund.lookup()" class="secondary" [disabled]="refund.lookingUp || refund.refunding">
            {{ refund.lookingUp ? 'Looking up…' : 'Lookup Payment' }}
          </button>
        </div>
        <p class="error" *ngIf="refund.lookupError">{{ refund.lookupError }}</p>
        <p class="error" *ngIf="refund.refundError">{{ refund.refundError }}</p>
        <p class="muted" *ngIf="refund.confirmCancelled">Refund cancelled before submission.</p>
        <p class="success" *ngIf="refund.refundResult as res">
          Refunded <code>{{ res.paymentId }}</code> ({{ format(res.amountCents) }}) →
          <strong>{{ res.status }}</strong> · Entry <code>{{ shortId(res.refundJournalEntryId) }}</code> ·
          New balance: {{ format(res.newBalanceCents) }}
        </p>
        <div *ngIf="refund.payment as p" class="report-summary">
          <p>
            Status:
            <span
              class="badge"
              [class.badge-ok]="p.status === 'COMPLETED'"
              [class.badge-neutral]="p.status === 'REFUNDED'"
              [class.badge-warn]="p.status !== 'COMPLETED' && p.status !== 'REFUNDED'"
            >{{ p.status }}</span>
          </p>
          <dl class="detail-grid">
            <div><dt>Payment ID</dt><dd><code>{{ p.id }}</code></dd></div>
            <div><dt>Account ID</dt><dd><code>{{ p.accountId }}</code></dd></div>
            <div><dt>Type</dt><dd>{{ p.type }}</dd></div>
            <div><dt>Amount</dt><dd>{{ format(p.amountCents) }}</dd></div>
            <div><dt>Counterparty</dt><dd>{{ p.counterparty ?? '—' }}</dd></div>
            <div><dt>Created</dt><dd>{{ p.createdAt }}</dd></div>
          </dl>
          <div class="controls-row" *ngIf="refund.canRefund || refund.refunding">
            <input
              type="text"
              autocomplete="off"
              name="refundReason"
              maxlength="200"
              placeholder="Optional refund reason"
              [value]="refund.reasonInput"
              (input)="onRefundReasonInput($event)"
            />
            <button (click)="refund.submitRefund()" class="danger" [disabled]="!refund.canRefund">
              {{ refund.refunding ? 'Refunding…' : 'Issue Refund' }}
            </button>
          </div>
          <p class="muted" *ngIf="p.status === 'REFUNDED'">
            This payment has already been refunded and cannot be refunded again.
          </p>
          <p class="muted" *ngIf="p.status !== 'REFUNDED' && p.type !== 'DEBIT'">
            Only <code>DEBIT</code> payments are eligible for compensating refunds.
          </p>
        </div>
      </section>

      <section class="panel">
        <div class="panel-header">
          <h2>Outbox &amp; DLQ</h2>
          <div class="inline-actions">
            <label class="sr-only" for="outboxStatusFilter">Outbox status filter</label>
            <select
              id="outboxStatusFilter"
              name="outboxStatusFilter"
              [value]="outbox.statusFilter"
              (change)="onOutboxFilterChange($event)"
              [disabled]="outbox.loading"
            >
              <option *ngFor="let opt of statusOptions" [value]="opt">{{ opt }}</option>
            </select>
            <button (click)="outbox.load()" class="secondary" [disabled]="outbox.loading">
              {{ outbox.loading ? 'Loading…' : 'Refresh' }}
            </button>
          </div>
        </div>
        <p class="muted">
          Inspect outbox deliveries and requeue <code>DEAD_LETTER</code> events back to <code>PENDING</code>.
          Payloads are omitted from list responses.
        </p>
        <p class="error" *ngIf="outbox.error">{{ outbox.error }}</p>
        <p class="error" *ngIf="outbox.replayError">{{ outbox.replayError }}</p>
        <p class="success" *ngIf="outbox.replayedEvent as ev">
          Requeued <code>{{ ev.id }}</code> → <strong>{{ ev.status }}</strong> (attempts: {{ ev.attempts }}/{{ ev.maxAttempts }})
        </p>
        <p class="muted" *ngIf="!outbox.hasLoaded && !outbox.loading && !outbox.error">
          Apply an <code>X-Admin-Api-Key</code> above or click <strong>Refresh</strong> to load outbox events.
        </p>
        <p *ngIf="outbox.loading">Loading outbox events…</p>
        <p class="muted" *ngIf="outbox.hasLoaded && !outbox.loading && outbox.events.length === 0">
          {{ emptyOutboxMessage }}
        </p>
        <div class="table-wrap" *ngIf="outbox.events.length > 0">
          <table class="outbox-table">
            <thead>
              <tr>
                <th>Event ID</th>
                <th>Type</th>
                <th>Aggregate</th>
                <th>Status</th>
                <th>Attempts</th>
                <th>Last Error</th>
                <th>Created</th>
                <th class="cell-actions">Action</th>
              </tr>
            </thead>
            <tbody>
              <tr *ngFor="let ev of outbox.events">
                <td><code [title]="ev.id">{{ shortId(ev.id) }}</code></td>
                <td>{{ ev.eventType }}</td>
                <td><code [title]="ev.aggregateId">{{ shortId(ev.aggregateId) }}</code></td>
                <td>
                  <span
                    class="badge"
                    [class.badge-ok]="ev.status === 'SENT'"
                    [class.badge-error]="ev.status === 'DEAD_LETTER'"
                    [class.badge-warn]="ev.status === 'FAILED'"
                    [class.badge-neutral]="ev.status === 'PENDING'"
                  >{{ ev.status }}</span>
                </td>
                <td>{{ ev.attempts }}/{{ ev.maxAttempts }}</td>
                <td class="cell-error" [title]="ev.lastError ?? ''">{{ ev.lastError ?? '—' }}</td>
                <td class="cell-nowrap" [title]="ev.createdAtIso">{{ formatTimestamp(ev.createdAtIso) }}</td>
                <td class="cell-actions">
                  <button
                    *ngIf="canReplay(ev)"
                    class="btn-sm"
                    (click)="outbox.replayRow(ev)"
                    [disabled]="outbox.replayingId !== null"
                  >
                    {{ outbox.replayingId === ev.id ? 'Replaying…' : 'Replay' }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div
          class="pagination-row"
          *ngIf="outbox.hasLoaded && (outbox.events.length > 0 || outbox.outboxOffset > 0)"
        >
          <span class="muted">{{ outbox.outboxRangeLabel }}</span>
          <div class="inline-actions">
            <button
              class="secondary btn-sm"
              (click)="outbox.prevOutboxPage()"
              [disabled]="outbox.loading || !outbox.hasPrevOutboxPage"
            >
              Previous
            </button>
            <button
              class="secondary btn-sm"
              (click)="outbox.nextOutboxPage()"
              [disabled]="outbox.loading || !outbox.hasNextOutboxPage"
            >
              Next
            </button>
          </div>
        </div>
        <div class="replay-fallback">
          <p class="muted">Manual replay by UUID</p>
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
            <button (click)="replayDlq()" class="secondary" [disabled]="outbox.replayingId !== null">
              {{ outbox.replayingId === replayEventId.trim() && replayEventId.trim() ? 'Replaying…' : 'Replay UUID' }}
            </button>
          </div>
        </div>
      </section>

      <section class="panel">
        <div class="panel-header">
          <h2>BFF Account Overview</h2>
          <div class="inline-actions">
            <span
              *ngIf="bff.cacheStatus as cs"
              class="badge"
              [class.badge-ok]="cs === 'HIT'"
              [class.badge-neutral]="cs !== 'HIT'"
            >X-Cache: {{ cs }}</span>
            <span
              *ngIf="bff.overview as ov"
              class="badge"
              [class.badge-warn]="ov.partial"
              [class.badge-ok]="!ov.partial"
            >{{ ov.partial ? 'PARTIAL' : 'COMPLETE' }}</span>
            <button
              *ngIf="bff.overview"
              (click)="bff.reset()"
              class="secondary"
              [disabled]="bff.loading"
            >
              Clear
            </button>
          </div>
        </div>
        <p class="muted">
          Public read via <code>GET /api/v1/bff/accounts/&#123;id&#125;/overview</code> (no admin key required).
          Aggregates account balance, ledger totals, recent statement count, and outbox status counts with short TTL cache.
        </p>
        <div class="controls-row">
          <label class="sr-only" for="bffAccountSelect">Select account</label>
          <select
            id="bffAccountSelect"
            name="bffAccountSelect"
            class="account-select"
            [value]="selectedBffAccountId"
            (change)="onBffAccountSelect($event)"
            [disabled]="bff.loading || accounts.length === 0"
          >
            <option value="">Select account…</option>
            <option *ngFor="let a of accounts" [value]="a.id">{{ a.ownerName }} ({{ shortId(a.id) }})</option>
          </select>
          <input
            type="text"
            autocomplete="off"
            name="bffAccountId"
            placeholder="Account UUID"
            [value]="bff.accountIdInput"
            (input)="onBffAccountIdInput($event)"
            (keydown.enter)="bff.load()"
          />
          <button (click)="bff.load()" [disabled]="bff.loading">
            {{ bff.loading ? 'Loading…' : 'Load Overview' }}
          </button>
        </div>
        <p class="error" *ngIf="bff.error">{{ bff.error }}</p>
        <div *ngIf="bff.overview as ov" class="report-summary">
          <div class="warning-banner" *ngIf="ov.partial">
            Degraded response (<code>partial: true</code>). Unavailable sections:
            <strong>{{ ov.degradedSections.join(', ') }}</strong>
          </div>
          <div class="bff-grid">
            <div class="bff-card">
              <h3>Balance</h3>
              <p class="bff-value">{{ format(ov.account.balanceCents, ov.account.currency) }}</p>
              <p class="bff-sub">{{ ov.account.ownerName }} · {{ ov.account.status }}</p>
            </div>
            <div class="bff-card">
              <h3>Ledger Totals</h3>
              <ng-container *ngIf="ov.journalTotals as jt; else degradedJournal">
                <p class="bff-value">Dr {{ format(jt.debitTotalCents, ov.account.currency) }}</p>
                <p class="bff-sub">Cr {{ format(jt.creditTotalCents, ov.account.currency) }}</p>
              </ng-container>
              <ng-template #degradedJournal>
                <p class="bff-sub">Unavailable (degraded)</p>
              </ng-template>
            </div>
            <div class="bff-card">
              <h3>Recent Statement</h3>
              <p class="bff-value">{{ ov.recentTransactions.length }} txn(s)</p>
              <p class="bff-sub">
                limit {{ ov.limit }}<span *ngIf="ov.degradedSections.includes('statement')"> · degraded</span>
              </p>
            </div>
            <div class="bff-card">
              <h3>Outbox Status</h3>
              <ng-container *ngIf="ov.outboxSummary as ob; else degradedOutbox">
                <p class="bff-value">{{ ob.totalEvents }} event(s)</p>
                <div class="bff-counts">
                  <span class="badge badge-neutral">PENDING {{ ob.pendingCount }}</span>
                  <span class="badge badge-ok">SENT {{ ob.sentCount }}</span>
                  <span class="badge badge-warn">FAILED {{ ob.failedCount }}</span>
                  <span class="badge badge-error">DLQ {{ ob.deadLetterCount }}</span>
                </div>
              </ng-container>
              <ng-template #degradedOutbox>
                <p class="bff-sub">Unavailable (degraded)</p>
              </ng-template>
            </div>
          </div>
        </div>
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

      <section class="panel">
        <div class="panel-header">
          <h2>Audit log</h2>
          <button (click)="loadAudit()" class="secondary" [disabled]="auditLoading">
            {{ auditLoading ? 'Loading…' : 'Refresh' }}
          </button>
        </div>
        <p class="error" *ngIf="auditError">{{ auditError }}</p>
        <p class="muted" *ngIf="!auditHasLoaded && !auditLoading && !auditError">
          Apply an <code>X-Admin-Api-Key</code> above or click <strong>Refresh</strong> to load audit events (up to {{ auditLimit }} most recent).
        </p>
        <p *ngIf="auditLoading">Loading audit events…</p>
        <p class="muted" *ngIf="auditHasLoaded && !auditLoading && audit.length === 0">No audit events yet.</p>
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
      </section>
    </main>
  `,
})
export class AppComponent implements OnInit {
  private api = inject(ApiService);
  readonly statusOptions = OUTBOX_STATUS_OPTIONS;
  readonly bff = new BffController({
    getAccountOverview: (id, limit) => firstValueFrom(this.api.getAccountOverview(id, limit)),
  });
  readonly outbox = new OutboxController({
    listOutbox: (status, limit, offset) => firstValueFrom(this.api.listOutbox(status, limit, offset)),
    replayOutboxEvent: (id) => firstValueFrom(this.api.replayOutboxEvent(id)),
    refreshReconcile: () => this.runReconcile(),
    refreshAudit: () => this.loadAudit(),
  });
  readonly refund = new RefundController({
    lookupPayment: (id) => firstValueFrom(this.api.getPayment(id)),
    refundPayment: (id, key, reason) => firstValueFrom(this.api.refundPayment(id, key, reason)),
    confirmRefund: (p) =>
      confirm(`Refund ${formatCents(p.amountCents)} for payment ${p.id}? This posts a compensating ledger entry.`),
    refreshAfterRefund: () => this.refreshAfterRefund(),
  });

  readonly auditLimit = DEFAULT_AUDIT_LIMIT;
  accounts: Account[] = [];
  audit: AuditEvent[] = [];
  auditLoading = false;
  auditError = '';
  auditHasLoaded = false;
  error = '';
  loading = false;
  busyId: string | null = null;

  apiKeyInput = '';
  reconciling = false;
  reconcileError = '';
  reconciliation: ReconciliationReport | null = null;

  replayEventId = '';

  get hasApiKey(): boolean {
    return this.api.hasAdminApiKey();
  }

  get emptyOutboxMessage(): string {
    return getOutboxEmptyMessage(this.outbox.statusFilter);
  }

  get selectedBffAccountId(): string {
    const current = this.bff.accountIdInput.trim();
    return this.accounts.some((a) => a.id === current) ? current : '';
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
    this.auditError = '';
    this.outbox.clearMessages();
    this.refund.clearMessages();
    this.loadAudit();
    void this.outbox.load();
  }

  clearApiKey(): void {
    this.api.clearAdminApiKey();
    this.apiKeyInput = '';
    this.audit = [];
    this.auditError = '';
    this.auditHasLoaded = false;
    this.refund.reset();
  }

  onRefundPaymentIdInput(event: Event): void {
    this.refund.paymentIdInput = (event.target as HTMLInputElement).value;
  }

  onRefundReasonInput(event: Event): void {
    this.refund.reasonInput = (event.target as HTMLInputElement).value;
  }

  private refreshAfterRefund(): void {
    this.reload();
    this.runReconcile();
    if (!this.hasApiKey && !this.auditHasLoaded) {
      this.loadAudit();
    }
    if (!this.hasApiKey && !this.outbox.hasLoaded) {
      void this.outbox.load();
    }
  }

  onOutboxFilterChange(event: Event): void {
    const value = (event.target as HTMLSelectElement).value as OutboxStatusFilter;
    void this.outbox.setFilter(value);
  }

  onBffAccountSelect(event: Event): void {
    const value = (event.target as HTMLSelectElement).value;
    if (value) {
      this.bff.accountIdInput = value;
      this.bff.clearMessages();
    }
  }

  onBffAccountIdInput(event: Event): void {
    this.bff.accountIdInput = (event.target as HTMLInputElement).value;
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
    if (this.hasApiKey || this.auditHasLoaded) {
      this.loadAudit();
    }
    if (this.hasApiKey || this.outbox.hasLoaded) {
      void this.outbox.load();
    }
  }

  loadAudit(): void {
    this.auditLoading = true;
    this.auditError = '';
    this.api.listAudit({ limit: this.auditLimit }).subscribe({
      next: (a) => {
        this.audit = a;
        this.auditHasLoaded = true;
        this.auditLoading = false;
      },
      error: (e) => {
        if (isAdminAuthErrorStatus(extractHttpStatus(e))) {
          this.audit = [];
          this.auditHasLoaded = false;
        }
        this.auditError = extractErrorMessage(e, 'Failed to load audit');
        this.auditLoading = false;
      },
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
    this.outbox.replayError = '';
    this.outbox.replayedEvent = null;
    if (!isValidUuid(trimmed)) {
      this.outbox.replayError = 'Enter a valid outbox event UUID.';
      return;
    }
    this.outbox.replayingId = trimmed;
    this.api.replayOutboxEvent(trimmed).subscribe({
      next: (event) => {
        this.outbox.replayedEvent = event;
        this.outbox.replayingId = null;
        this.runReconcile();
        this.loadAudit();
        if (this.outbox.hasLoaded) {
          void this.outbox.load();
        }
      },
      error: (e) => {
        this.outbox.replayError = extractErrorMessage(e, 'DLQ replay failed');
        this.outbox.replayingId = null;
      },
    });
  }

  canReplay(event: OutboxEventSummary): boolean {
    return canReplayOutboxEvent(event);
  }

  shortId(id: string): string {
    return id.length > 8 ? id.slice(0, 8) : id;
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

  formatTimestamp(iso: string): string {
    return formatCompactTimestamp(iso);
  }
}
