-- S27: cancellation of a confirmed booking. The saga re-opens into cancelling states and ends
-- CANCELLED; the booking goes CONFIRMED -> CANCELLING -> CANCELLED; the hold CONFIRMED -> CANCELLED.
ALTER TABLE saga_instances DROP CONSTRAINT saga_state_known;
ALTER TABLE saga_instances ADD CONSTRAINT saga_state_known CHECK (state IN (
  'STARTED','INVENTORY_HELD','COINS_RESERVED','PAYMENT_AUTHORIZED','TICKETED','COINS_COMMITTED','CONFIRMED',
  'COMPENSATING_PAYMENT','COMPENSATING_COINS','COMPENSATING_INVENTORY','COMPENSATED',
  'CANCELLING_PAYMENT','CANCELLING_COINS','CANCELLING_INVENTORY','CANCELLED'));

DROP INDEX idx_saga_due;
CREATE INDEX idx_saga_due ON saga_instances(next_retry_at) WHERE state NOT IN ('CONFIRMED','COMPENSATED','CANCELLED');

ALTER TABLE saga_step_log DROP CONSTRAINT saga_step_log_direction_check;
ALTER TABLE saga_step_log ADD CONSTRAINT saga_step_log_direction_check
  CHECK (direction IN ('FORWARD','COMPENSATE','CANCEL'));

ALTER TABLE bookings DROP CONSTRAINT bookings_status_check;
ALTER TABLE bookings ADD CONSTRAINT bookings_status_check
  CHECK (status IN ('PENDING','CONFIRMED','FAILED','CANCELLING','CANCELLED'));

ALTER TABLE holds DROP CONSTRAINT holds_status_check;
ALTER TABLE holds ADD CONSTRAINT holds_status_check
  CHECK (status IN ('ACTIVE','CONFIRMED','RELEASED','EXPIRED','CANCELLED'));
