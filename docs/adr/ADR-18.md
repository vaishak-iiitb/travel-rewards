# ADR-18 Seat holds

**Decision:** A hold is a row in `holds` (`ACTIVE -> CONFIRMED | RELEASED | EXPIRED`) with an `expires_at`, written in the same transaction as the fare-bucket decrement. A sweeper expires due holds with `FOR UPDATE SKIP LOCKED` and restores their seats in that same transaction. The TTL is 10 minutes, and the saga can extend it up to a hard cap of 15 minutes while payment is in flight.

**Implementation notes (S16):**
- `UNIQUE(booking_id)` makes a hold idempotent per booking. The hold row is inserted *before* the decrement (`ON CONFLICT DO NOTHING`), so a concurrent retry waits on the unique index and then returns the existing hold. A sold-out decrement rolls the insert back.
- Confirm is `UPDATE ... WHERE status = 'ACTIVE' AND expires_at > now`. A hold past its TTL can't be confirmed even if the sweeper hasn't run yet, so expiry vs confirm is a single atomic decision in the database. It never depends on the sweeper's timing.
- The lock order is the same everywhere: hold row, then bucket row.

**Chosen over:**
- Redis keys with a TTL: two stores can disagree, and keyspace expiry notifications are lossy.
- Holding row locks for the whole checkout: it ties up connections and locks for minutes.
- No hold at all: users could pay for a seat that is gone.

**When the alternative wins:** a Redis TTL is fine for soft, advisory holds (a "someone is looking at this" banner) where losing one costs nothing.
