import {
  canRefundPayment,
  formatRefundErrorMessage,
  generateIdempotencyKey,
  isValidUuid,
} from './admin-client';
import type { PaymentSummary, RefundResult } from './models';

export interface RefundControllerPort {
  lookupPayment(paymentId: string): Promise<PaymentSummary>;
  refundPayment(paymentId: string, idempotencyKey: string, reason?: string): Promise<RefundResult>;
  confirmRefund(payment: PaymentSummary): boolean;
  refreshAfterRefund(): void;
  generateIdempotencyKey?: () => string;
}

export class RefundController {
  paymentIdInput = '';
  reasonInput = '';
  payment: PaymentSummary | null = null;
  lookingUp = false;
  lookupError = '';
  refunding = false;
  refundError = '';
  refundResult: RefundResult | null = null;
  lastIdempotencyKey = '';
  confirmCancelled = false;

  constructor(private readonly port: RefundControllerPort) {}

  get canRefund(): boolean {
    return canRefundPayment(this.payment) && !this.refunding && !this.lookingUp;
  }

  async lookup(): Promise<void> {
    const trimmed = this.paymentIdInput.trim();
    this.clearMessages();
    this.refundResult = null;
    if (!isValidUuid(trimmed)) {
      this.payment = null;
      this.lookupError = 'Enter a valid payment UUID.';
      return;
    }
    this.lookingUp = true;
    try {
      this.payment = await this.port.lookupPayment(trimmed);
    } catch (err) {
      this.payment = null;
      this.lookupError = formatRefundErrorMessage(err, 'Failed to look up payment');
    } finally {
      this.lookingUp = false;
    }
  }

  async submitRefund(): Promise<void> {
    const target = this.payment;
    if (!target || this.refunding) {
      return;
    }
    this.refundError = '';
    this.refundResult = null;
    this.confirmCancelled = false;

    if (!canRefundPayment(target)) {
      this.refundError = target.status === 'REFUNDED'
        ? 'Payment has already been refunded.'
        : 'Only COMPLETED debit payments can be refunded.';
      return;
    }
    if (!this.port.confirmRefund(target)) {
      this.confirmCancelled = true;
      return;
    }

    const key = (this.port.generateIdempotencyKey ?? generateIdempotencyKey)();
    const reason = this.reasonInput.trim() || undefined;
    this.lastIdempotencyKey = key;
    this.refunding = true;
    try {
      const result = await this.port.refundPayment(target.id, key, reason);
      this.refundResult = result;
      this.payment = { ...target, status: result.status };
      this.reasonInput = '';
      this.port.refreshAfterRefund();
    } catch (err) {
      this.refundError = formatRefundErrorMessage(err, 'Refund failed');
    } finally {
      this.refunding = false;
    }
  }

  clearMessages(): void {
    this.lookupError = '';
    this.refundError = '';
    this.confirmCancelled = false;
  }

  reset(): void {
    this.payment = null;
    this.refundResult = null;
    this.reasonInput = '';
    this.lastIdempotencyKey = '';
    this.clearMessages();
  }
}
