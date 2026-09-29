-- Reliability primitives shared by every service (platform-commons, S3).
-- Identical copy lives in rewards-service, booking-service and
-- payment-simulator's db/migration - see ADR-28: shared *infrastructure*
-- SQL is duplicated per service on purpose, each service still owns its own
-- schema/migration history independently (ADR-04, DB per service).
--
-- IMPORTANT for future migrations in this service: these three tables
-- (outbox, processed_messages, idempotency_keys) are now created here, in
-- V001. Any later migration that also defines them (e.g. a V00x__init.sql
-- copied verbatim from blueprint section 5.5/5.6, which repeats them under
-- "Cross-cutting tables") MUST have those CREATE TABLE statements removed
-- and MUST use a version number after this one (V002 or later), never V001.

CREATE TABLE outbox (
  id BIGSERIAL PRIMARY KEY,
  event_id UUID NOT NULL UNIQUE,
  topic TEXT NOT NULL,
  aggregate_type TEXT NOT NULL,
  aggregate_id TEXT NOT NULL,                    -- used as the Kafka partition key
  payload JSONB NOT NULL,
  headers JSONB NOT NULL DEFAULT '{}',
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  published_at TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox(id) WHERE published_at IS NULL;

CREATE TABLE processed_messages (
  consumer TEXT NOT NULL,
  message_id UUID NOT NULL,
  processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, message_id)
);

CREATE TABLE idempotency_keys (
  idem_key TEXT NOT NULL,
  scope TEXT NOT NULL,                           -- user id or service principal
  request_hash TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('IN_PROGRESS','COMPLETED')),
  response_status INT,
  response_body JSONB,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (scope, idem_key)
);
