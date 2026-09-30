-- Full rewards-service domain schema (blueprint section 5.5), minus outbox /
-- processed_messages / idempotency_keys, which already exist from
-- V001__reliability_primitives.sql (see docs/STATE.md for why V001 is taken).
--
-- Created in one migration (S4) even though S4's Java code only touches the
-- ledger_* tables: coin_wallets/coin_lots/coin_reservations (S5-S6) and
-- reward_rules/earn_decisions/reward_cap_usage (S7) are pure Java sessions
-- against a schema that already exists, matching how the blueprint lays out
-- section 5.5 as a single coherent DDL file.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE users (
  id UUID PRIMARY KEY,
  email TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','BLOCKED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE cards (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  last4 CHAR(4) NOT NULL,
  network TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'ACTIVE'
);
CREATE INDEX idx_cards_user ON cards(user_id);

CREATE TABLE card_transactions (
  id UUID PRIMARY KEY,
  external_txn_id TEXT NOT NULL UNIQUE,          -- idempotency at the business level
  card_id UUID NOT NULL REFERENCES cards(id),
  user_id UUID NOT NULL REFERENCES users(id),
  merchant_name TEXT NOT NULL,
  mcc CHAR(4) NOT NULL,
  category TEXT NOT NULL,
  amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
  currency CHAR(3) NOT NULL DEFAULT 'INR',
  status TEXT NOT NULL CHECK (status IN ('AUTHORIZED','CLEARED','REVERSED','REFUNDED','DECLINED')),
  authorized_at TIMESTAMPTZ,
  cleared_at TIMESTAMPTZ,
  version BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX idx_txn_user_time ON card_transactions(user_id, authorized_at DESC);

CREATE TABLE card_transaction_events (
  id UUID PRIMARY KEY,
  card_transaction_id UUID NOT NULL REFERENCES card_transactions(id),
  event_type TEXT NOT NULL,
  message_id UUID NOT NULL UNIQUE,               -- Kafka event_id; dedupe
  occurred_at TIMESTAMPTZ NOT NULL,
  payload JSONB NOT NULL
);

CREATE TABLE reward_rules (
  rule_id TEXT NOT NULL,
  version INT NOT NULL,
  priority INT NOT NULL,
  stacking TEXT NOT NULL CHECK (stacking IN ('EXCLUSIVE','ADDITIVE')),
  conditions JSONB NOT NULL,
  action JSONB NOT NULL,
  cap JSONB,
  effective_from TIMESTAMPTZ NOT NULL,
  effective_to TIMESTAMPTZ,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  PRIMARY KEY (rule_id, version)
);

CREATE TABLE coin_wallets (
  user_id UUID PRIMARY KEY REFERENCES users(id),
  available BIGINT NOT NULL DEFAULT 0 CHECK (available >= 0),
  reserved  BIGINT NOT NULL DEFAULT 0 CHECK (reserved  >= 0),
  version BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE coin_lots (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  original BIGINT NOT NULL CHECK (original > 0),
  remaining BIGINT NOT NULL CHECK (remaining >= 0 AND remaining <= original),
  earned_at TIMESTAMPTZ NOT NULL,
  expires_at TIMESTAMPTZ NOT NULL,
  source_journal_id UUID NOT NULL
);
CREATE INDEX idx_lots_fefo ON coin_lots(user_id, expires_at, id) WHERE remaining > 0;
CREATE INDEX idx_lots_expiry ON coin_lots(expires_at) WHERE remaining > 0;

CREATE TABLE coin_reservations (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  booking_ref TEXT NOT NULL UNIQUE,              -- idempotency: one reservation per booking
  amount BIGINT NOT NULL CHECK (amount > 0),
  status TEXT NOT NULL CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED')),
  expires_at TIMESTAMPTZ NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_res_expiry ON coin_reservations(expires_at) WHERE status = 'RESERVED';

CREATE TABLE coin_lot_allocations (
  reservation_id UUID NOT NULL REFERENCES coin_reservations(id),
  lot_id UUID NOT NULL REFERENCES coin_lots(id),
  amount BIGINT NOT NULL CHECK (amount > 0),
  PRIMARY KEY (reservation_id, lot_id)
);

CREATE TABLE ledger_accounts (
  id UUID PRIMARY KEY,
  code TEXT NOT NULL UNIQUE,                     -- e.g. USER:<uuid>:COINS, SYS:REWARDS_EXPENSE
  type TEXT NOT NULL CHECK (type IN ('LIABILITY','EXPENSE','REVENUE','CONTRA')),
  user_id UUID
);

CREATE TABLE ledger_journals (
  id UUID PRIMARY KEY,
  source_type TEXT NOT NULL,                     -- EARN, REDEEM, EXPIRE, CLAWBACK, REDEEM_REFUND
  source_id TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (source_type, source_id)                -- idempotent posting
);

CREATE TABLE ledger_entries (
  id BIGSERIAL PRIMARY KEY,
  journal_id UUID NOT NULL REFERENCES ledger_journals(id),
  account_id UUID NOT NULL REFERENCES ledger_accounts(id),
  direction TEXT NOT NULL CHECK (direction IN ('DEBIT','CREDIT')),
  amount BIGINT NOT NULL CHECK (amount > 0)
);
CREATE INDEX idx_entries_journal ON ledger_entries(journal_id);
CREATE INDEX idx_entries_account ON ledger_entries(account_id);

-- Append-only enforcement: block UPDATE/DELETE on ledger tables
CREATE OR REPLACE FUNCTION forbid_mutation() RETURNS trigger AS $$
BEGIN RAISE EXCEPTION 'ledger is append-only'; END; $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_journals_immutable BEFORE UPDATE OR DELETE ON ledger_journals
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

CREATE TABLE earn_decisions (
  id UUID PRIMARY KEY,
  card_transaction_id UUID NOT NULL REFERENCES card_transactions(id),
  rule_id TEXT NOT NULL, rule_version INT NOT NULL,
  coins BIGINT NOT NULL CHECK (coins >= 0),
  journal_id UUID REFERENCES ledger_journals(id)
);

CREATE TABLE reward_cap_usage (
  user_id UUID NOT NULL,
  rule_id TEXT NOT NULL,
  period_key TEXT NOT NULL,                      -- e.g. '2026-10'
  used BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, rule_id, period_key)
);
