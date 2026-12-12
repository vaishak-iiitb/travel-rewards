-- S19: the saga's states and step-log outcomes as constraints, and an append-only step log.
ALTER TABLE saga_instances ADD CONSTRAINT saga_state_known CHECK (state IN (
  'STARTED','INVENTORY_HELD','COINS_RESERVED','PAYMENT_AUTHORIZED','TICKETED','COINS_COMMITTED','CONFIRMED',
  'COMPENSATING_PAYMENT','COMPENSATING_COINS','COMPENSATING_INVENTORY','COMPENSATED'));
ALTER TABLE saga_instances ADD CONSTRAINT saga_attempt_non_negative CHECK (attempt >= 0);

-- The due-saga index named FAILED as terminal; the orchestrator never uses it (a failed booking's
-- saga ends COMPENSATED), so recreate the index over the real terminal states.
DROP INDEX idx_saga_due;
CREATE INDEX idx_saga_due ON saga_instances(next_retry_at) WHERE state NOT IN ('CONFIRMED','COMPENSATED');

ALTER TABLE saga_step_log ADD CONSTRAINT saga_step_outcome_known
  CHECK (outcome IN ('STARTED','SUCCEEDED','SKIPPED','FAILED','RETRYING'));

-- History is evidence: no UPDATE, no DELETE (a TRUNCATE by an operator is still possible).
CREATE FUNCTION saga_step_log_append_only() RETURNS trigger AS $$
BEGIN
  RAISE EXCEPTION 'saga_step_log is append-only (% refused)', TG_OP;
END $$ LANGUAGE plpgsql;
CREATE TRIGGER saga_step_log_append_only BEFORE UPDATE OR DELETE ON saga_step_log
  FOR EACH ROW EXECUTE FUNCTION saga_step_log_append_only();
