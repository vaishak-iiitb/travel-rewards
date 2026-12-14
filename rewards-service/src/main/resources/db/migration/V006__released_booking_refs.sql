-- S20: release-by-booking_ref for saga compensation. When the saga gives up on a reserve whose
-- outcome it never learned, it releases by booking_ref. If no reservation exists yet, a tombstone
-- is left so that the delayed reserve, should it still arrive, is refused instead of creating an
-- orphan reservation. Same idea as payment-simulator's voided_references (S14).
CREATE TABLE released_booking_refs (
  booking_ref TEXT PRIMARY KEY,
  released_at TIMESTAMPTZ NOT NULL
);
