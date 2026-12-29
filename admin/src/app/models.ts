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

export interface AuditQueryOptions {
  limit?: number;
  actor?: string;
  action?: string;
}

export interface AccountDiscrepancy {
  accountId: string;
  cachedBalanceCents: number;
  ledgerBalanceCents: number;
  deltaCents: number;
}

export interface ReconciliationReport {
  balanced: boolean;
  checkedAccounts: number;
  discrepancies: AccountDiscrepancy[];
  totalDebitCents: number;
  totalCreditCents: number;
}

export type OutboxEventStatus = 'PENDING' | 'SENT' | 'FAILED' | 'DEAD_LETTER';

export type OutboxStatusFilter = OutboxEventStatus | 'ALL';

export interface OutboxEvent {
  id: string;
  aggregateType: string;
  aggregateId: string;
  eventType: string;
  payload: string;
  status: OutboxEventStatus;
  attempts: number;
  maxAttempts: number;
  nextAttemptAtIso: string;
  lastError: string | null;
  createdAtIso: string;
}

export interface OutboxEventSummary {
  id: string;
  aggregateType: string;
  aggregateId: string;
  eventType: string;
  status: OutboxEventStatus;
  attempts: number;
  maxAttempts: number;
  nextAttemptAtIso: string;
  lastError: string | null;
  createdAtIso: string;
  updatedAtIso: string;
}

export interface OutboxEventList {
  events: OutboxEventSummary[];
  statusFilter: OutboxEventStatus | null;
  limit: number;
}

export interface PaymentSummary {
  id: string;
  accountId: string;
  type: string;
  amountCents: number;
  status: string;
  counterparty: string | null;
  createdAt: string;
}

export interface RefundRequest {
  idempotencyKey?: string;
  reason?: string;
}

export interface RefundResult {
  paymentId: string;
  refundJournalEntryId: string;
  accountId: string;
  amountCents: number;
  newBalanceCents: number;
  status: string;
}

export type BffCacheStatus = 'HIT' | 'MISS' | 'UNKNOWN';

export type BffDegradedSection = 'statement' | 'journal' | 'outbox';

export interface TransactionSummary {
  id: string;
  accountId: string;
  type: string;
  amountCents: number;
  counterparty: string | null;
  createdAtIso: string;
}

export interface AccountJournalTotals {
  debitTotalCents: number;
  creditTotalCents: number;
}

export interface AccountOutboxSummary {
  totalEvents: number;
  pendingCount: number;
  failedCount: number;
  sentCount: number;
  deadLetterCount: number;
}

export interface AccountOverview {
  account: Account;
  recentTransactions: TransactionSummary[];
  journalTotals?: AccountJournalTotals | null;
  outboxSummary?: AccountOutboxSummary | null;
  partial: boolean;
  degradedSections: BffDegradedSection[];
  limit: number;
}

export interface BffOverviewResponse {
  overview: AccountOverview;
  cacheStatus: BffCacheStatus;
}
