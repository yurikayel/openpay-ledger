import {
  DEFAULT_BFF_OVERVIEW_LIMIT,
  formatBffErrorMessage,
  isValidUuid,
} from './admin-client';
import type {
  AccountOverview,
  BffCacheStatus,
  BffOverviewResponse,
} from './models';

export interface BffControllerPort {
  getAccountOverview(accountId: string, limit: number): Promise<BffOverviewResponse>;
}

export class BffController {
  accountIdInput = '';
  limit = DEFAULT_BFF_OVERVIEW_LIMIT;
  overview: AccountOverview | null = null;
  cacheStatus: BffCacheStatus | null = null;
  loading = false;
  error = '';

  constructor(private readonly port: BffControllerPort) {}

  async load(accountId?: string): Promise<void> {
    if (accountId !== undefined) {
      this.accountIdInput = accountId;
    }
    const trimmed = this.accountIdInput.trim();
    this.error = '';
    if (!isValidUuid(trimmed)) {
      this.overview = null;
      this.cacheStatus = null;
      this.error = 'Enter a valid account UUID.';
      return;
    }
    this.loading = true;
    try {
      const response = await this.port.getAccountOverview(trimmed, this.limit);
      this.overview = response.overview;
      this.cacheStatus = response.cacheStatus;
    } catch (err) {
      this.overview = null;
      this.cacheStatus = null;
      this.error = formatBffErrorMessage(err, 'Failed to load account overview');
    } finally {
      this.loading = false;
    }
  }

  clearMessages(): void {
    this.error = '';
  }

  reset(): void {
    this.overview = null;
    this.cacheStatus = null;
    this.error = '';
  }
}
