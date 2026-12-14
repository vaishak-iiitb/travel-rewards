-- S18: keep passengers in the order the booking listed them (the first is the lead passenger).
-- UUIDv7 ids are random within one millisecond, so ORDER BY id does not preserve input order.
ALTER TABLE passengers ADD COLUMN seq SMALLINT;
UPDATE passengers p SET seq = n.rn
FROM (SELECT id, row_number() OVER (PARTITION BY booking_id ORDER BY id) AS rn FROM passengers) n
WHERE n.id = p.id;
ALTER TABLE passengers ALTER COLUMN seq SET NOT NULL;
ALTER TABLE passengers ADD CONSTRAINT passengers_booking_seq UNIQUE (booking_id, seq);
ALTER TABLE passengers ADD CONSTRAINT passengers_seq_range CHECK (seq BETWEEN 1 AND 9);
-- the unique index (booking_id, seq) serves lookups by booking_id
DROP INDEX idx_passengers_booking;
