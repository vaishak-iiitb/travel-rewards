-- S14: the simulated card gateway. No card numbers are ever stored: callers send a token
-- (tok_...), and the API rejects anything that looks like a PAN. Amounts are integer paise.

CREATE TABLE payments (
  id UUID PRIMARY KEY,
  merchant_ref TEXT NOT NULL UNIQUE,             -- the caller's order id (booking id): one payment per order
  amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
  currency CHAR(3) NOT NULL,
  card_token TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('AUTHORIZED','CAPTURED','VOIDED','REFUNDED','DECLINED')),
  decline_code TEXT,
  authorized_at TIMESTAMPTZ,                     -- null when declined
  auth_expires_at TIMESTAMPTZ,                   -- an uncaptured hold lapses after this
  captured_at TIMESTAMPTZ,
  voided_at TIMESTAMPTZ,
  refunded_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  CHECK ((status = 'DECLINED') = (decline_code IS NOT NULL))
);
CREATE INDEX idx_payments_status ON payments(status);

-- void-by-reference on an order the gateway has never seen leaves a tombstone, so an
-- authorization that arrives later for that order is refused (no orphan authorization).
CREATE TABLE voided_references (
  merchant_ref TEXT PRIMARY KEY,
  voided_at TIMESTAMPTZ NOT NULL
);
