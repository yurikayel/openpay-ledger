import {
  DEFAULT_OUTBOX_LIMIT,
  canReplayOutboxEvent,
  clampPageOffset,
  extractErrorMessage,
} from './admin-client';
import type {
  OutboxEvent,
  OutboxEventList,
  OutboxEventSummary,
  OutboxStatusFilter,
} from './models';

export interface OutboxControllerPort {
  listOutbox(status: OutboxStatusFilter, limit: number, offset: number): Promise<OutboxEventList>;
  replayOutboxEvent(id: string): Promise<OutboxEvent>;
  refreshReconcile(): void;
  refreshAudit(): void;
}

export class OutboxController {
  statusFilter: OutboxStatusFilter = 'DEAD_LETTER';
  limit = DEFAULT_OUTBOX_LIMIT;
  outboxOffset = 0;
  events: OutboxEventSummary[] = [];
  hasLoaded = false;
  loading = false;
  error = '';
  replayingId: string | null = null;
  replayError = '';
  replayedEvent: OutboxEvent | null = null;

  constructor(private readonly port: OutboxControllerPort) {}

  get hasPrevOutboxPage(): boolean {
    return this.outboxOffset > 0;
  }

  get hasNextOutboxPage(): boolean {
    return this.hasLoaded && this.events.length >= this.limit;
  }

  get outboxRangeLabel(): string {
    if (!this.hasLoaded) {
      return '';
    }
    if (this.events.length === 0) {
      return this.outboxOffset > 0 ? `Offset ${this.outboxOffset} (0 shown)` : '0 shown';
    }
    const start = this.outboxOffset + 1;
    const end = this.outboxOffset + this.events.length;
    return `Showing ${start}–${end}`;
  }

  async load(): Promise<void> {
    this.loading = true;
    this.error = '';
    try {
      const safeOffset = clampPageOffset(this.outboxOffset);
      this.outboxOffset = safeOffset;
      const response = await this.port.listOutbox(this.statusFilter, this.limit, safeOffset);
      this.events = response.events;
      this.hasLoaded = true;
    } catch (err) {
      this.error = extractErrorMessage(err, 'Failed to load outbox events');
    } finally {
      this.loading = false;
    }
  }

  async setFilter(filter: OutboxStatusFilter): Promise<void> {
    this.statusFilter = filter;
    this.outboxOffset = 0;
    await this.load();
  }

  async nextOutboxPage(): Promise<void> {
    if (this.loading || !this.hasNextOutboxPage) {
      return;
    }
    this.outboxOffset += this.limit;
    await this.load();
  }

  async prevOutboxPage(): Promise<void> {
    if (this.loading || this.outboxOffset <= 0) {
      return;
    }
    this.outboxOffset = Math.max(0, this.outboxOffset - this.limit);
    await this.load();
  }

  async replayRow(event: OutboxEventSummary): Promise<void> {
    if (!canReplayOutboxEvent(event) || this.replayingId !== null) {
      return;
    }
    this.replayError = '';
    this.replayedEvent = null;
    this.replayingId = event.id;
    try {
      this.replayedEvent = await this.port.replayOutboxEvent(event.id);
      this.port.refreshReconcile();
      this.port.refreshAudit();
      await this.load();
    } catch (err) {
      this.replayError = extractErrorMessage(err, 'DLQ replay failed');
    } finally {
      this.replayingId = null;
    }
  }

  clearMessages(): void {
    this.error = '';
    this.replayError = '';
  }
}
