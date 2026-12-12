-- S21: ticket numbers. 13 digits like an e-ticket number: a 3-digit carrier prefix (999 is not a
-- real carrier code; everything here is simulated) and 10 digits from a sequence, so they never collide.
CREATE SEQUENCE ticket_no_seq START 1000000 MAXVALUE 9999999999;
-- the PNR is 6 Crockford base32 characters (no I, L, O, U), upper case
ALTER TABLE bookings ADD CONSTRAINT bookings_pnr_format CHECK (pnr IS NULL OR pnr ~ '^[0-9A-HJKMNP-TV-Z]{6}$');
