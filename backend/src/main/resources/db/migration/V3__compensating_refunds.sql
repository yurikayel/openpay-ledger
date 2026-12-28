-- OpenPay Ledger — V3 compensating refunds (PostgreSQL 16 & H2 compatible DDL)
ALTER TABLE transactions DROP CONSTRAINT IF EXISTS transactions_status_check;
ALTER TABLE transactions
    ADD CONSTRAINT transactions_status_check
    CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'REFUNDED'));

ALTER TABLE journal_entries DROP CONSTRAINT IF EXISTS journal_entries_entry_type_check;
ALTER TABLE journal_entries
    ADD CONSTRAINT journal_entries_entry_type_check
    CHECK (entry_type IN ('PAYMENT', 'CREDIT', 'ADJUSTMENT', 'REFUND'));
