-- S27 cancellation: a COMMITTED reservation can be refunded when its booking is cancelled.
ALTER TABLE coin_reservations DROP CONSTRAINT coin_reservations_status_check;
ALTER TABLE coin_reservations ADD CONSTRAINT coin_reservations_status_check
  CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED','REFUNDED'));
