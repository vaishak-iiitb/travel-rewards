-- S12: refresh tokens with rotation and reuse detection (ADR-21).
-- Only a SHA-256 hash of each opaque token is stored: a database leak does not
-- leak usable tokens. All tokens issued from one login share a family_id. Presenting
-- a ROTATED (already used) token is treated as theft: the whole family is revoked.
CREATE TABLE refresh_tokens (
  id UUID PRIMARY KEY,
  family_id UUID NOT NULL,
  user_id UUID NOT NULL REFERENCES users(id),
  token_hash TEXT NOT NULL UNIQUE,
  status TEXT NOT NULL CHECK (status IN ('ACTIVE','ROTATED','REVOKED')),
  issued_at TIMESTAMPTZ NOT NULL,
  expires_at TIMESTAMPTZ NOT NULL,
  rotated_at TIMESTAMPTZ
);
CREATE INDEX idx_refresh_family ON refresh_tokens(family_id);
CREATE INDEX idx_refresh_user_active ON refresh_tokens(user_id) WHERE status = 'ACTIVE';
