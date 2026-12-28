-- OpenPay Ledger — initial schema (MVP)
CREATE EXTENSION IF NOT EXISTS "pgcrypto";

CREATE TABLE accounts (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_name  TEXT NOT NULL,
    email       TEXT NOT NULL UNIQUE,
    balance     BIGINT NOT NULL DEFAULT 0 CHECK (balance >= 0),
    currency    TEXT NOT NULL DEFAULT 'BRL',
    status      TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'BLOCKED')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE transactions (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id      UUID NOT NULL REFERENCES accounts(id),
    type            TEXT NOT NULL CHECK (type IN ('CREDIT', 'DEBIT', 'TRANSFER_OUT', 'TRANSFER_IN')),
    amount          BIGINT NOT NULL CHECK (amount > 0),
    counterparty    TEXT,
    idempotency_key TEXT UNIQUE,
    status          TEXT NOT NULL DEFAULT 'COMPLETED' CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED', 'REFUNDED')),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_transactions_account_created ON transactions(account_id, created_at DESC);

CREATE TABLE audit_events (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor       TEXT NOT NULL,
    action      TEXT NOT NULL,
    entity_type TEXT NOT NULL,
    entity_id   UUID,
    payload     JSONB,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE outbox_events (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_type  TEXT NOT NULL,
    aggregate_id    UUID NOT NULL,
    event_type      TEXT NOT NULL,
    payload         TEXT NOT NULL,
    status          TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'DEAD_LETTER')),
    attempts        INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts    INTEGER NOT NULL DEFAULT 5 CHECK (max_attempts > 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_outbox_events_poll ON outbox_events(status, next_attempt_at, created_at);

CREATE TABLE journal_entries (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    transaction_id  UUID REFERENCES transactions(id),
    idempotency_key TEXT UNIQUE,
    entry_type      TEXT NOT NULL CHECK (entry_type IN ('PAYMENT', 'CREDIT', 'ADJUSTMENT', 'REFUND')),
    description     TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE ledger_lines (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    journal_entry_id UUID NOT NULL REFERENCES journal_entries(id),
    account_id       UUID NOT NULL REFERENCES accounts(id),
    direction        TEXT NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_cents     BIGINT NOT NULL CHECK (amount_cents > 0),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_ledger_lines_account_created ON ledger_lines(account_id, created_at DESC);
CREATE INDEX idx_ledger_lines_entry ON ledger_lines(journal_entry_id);

-- Enforce append-only immutability on double-entry bookkeeping tables
CREATE OR REPLACE FUNCTION prevent_ledger_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Table % is append-only; % is not permitted', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_journal_entries_immutable
    BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_mutation();

CREATE TRIGGER trg_ledger_lines_immutable
    BEFORE UPDATE OR DELETE ON ledger_lines
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_mutation();

-- Seed system contra-accounts for double-entry bookkeeping
INSERT INTO accounts (id, owner_name, email, balance)
VALUES
    ('00000000-0000-0000-0000-000000000001', 'OpenPay Treasury', 'treasury@openpay.local', 0),
    ('00000000-0000-0000-0000-000000000002', 'OpenPay Merchant Clearing', 'clearing@openpay.local', 0)
ON CONFLICT (id) DO NOTHING;

-- Seed demo account (balance in centavos: R$ 1.500,00)
INSERT INTO accounts (owner_name, email, balance)
VALUES ('Yuri Kayel (demo)', 'demo@openpay.local', 150000);
