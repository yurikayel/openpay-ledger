import {
  DEFAULT_OUTBOX_LIMIT,
  canReplayOutboxEvent,
  extractErrorMessage,
} from './admin-client';
import type {
  OutboxEvent,
  OutboxEventList,
  OutboxEventSummary,
  OutboxStatusFilter,
} from './models';

export interface OutboxControllerPort {
  listOutbox(status: OutboxStatusFilter, limit: number): Promise<OutboxEventList>;
  replayOutboxEvent(id: string): Promise<OutboxEvent>;
  refreshReconcile(): void;
  refreshAudit(): void;
}

export class OutboxController {
  statusFilter: OutboxStatusFilter = 'DEAD_LETTER';
  limit = DEFAULT_OUTBOX_LIMIT;
  events: OutboxEventSummary[] = [];
  hasLoaded = false;
  loading = false;
  error = '';
  replayingId: string | null = null;
  replayError = '';
  replayedEvent: OutboxEvent | null = null;

  constructor(private readonly port: OutboxControllerPort) {}

  async load(): Promise<void> {
    this.loading = true;
    this.error = '';
    try {
      const response = await this.port.listOutbox(this.statusFilter, this.limit);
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
