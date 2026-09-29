# ADR-30 Time and IDs

**Decision:** timestamptz in UTC, inject java.time.Clock, UUIDv7 primary keys.

**Chosen over:** bigserial, UUIDv4, ULID.

**When the alternative wins:** bigserial wins for single-DB systems where ID predictability is fine and index size matters most.
