# S16: Inventory and holds

Decisions: ADR-17 (counters) and ADR-18 (holds). Code: `booking/inventory/`. Invariant 1: `seats_available >= 0` and `available + ACTIVE holds + CONFIRMED holds = total`, per fare bucket. `InventoryInvariant.violations()` checks it as a query.

## The statement that prevents overselling
```sql
UPDATE fare_buckets SET seats_available = seats_available - :n, version = version + 1
WHERE id = :id AND seats_available >= :n
RETURNING seats_available;          -- no row = sold out
```
Under Postgres's default READ COMMITTED isolation:
1. Two transactions run this on the same bucket. The first takes the row lock and decrements.
2. The second finds the row locked and **waits**. It does not fail, and it does not read a stale value and carry on.
3. When the first commits, Postgres re-reads the *latest* version of the row and **re-evaluates the WHERE clause** against it. This is EvalPlanQual.
4. If the seats are now gone, `seats_available >= :n` is false: the second update touches 0 rows and returns nothing, and the caller reports SOLD_OUT. If seats remain, the second decrement applies to the new value.

No retry loop, no SERIALIZABLE isolation, and no explicit `SELECT ... FOR UPDATE` are needed. The predicate and the write are one statement, and the row lock serializes them.

**Break-it.** I replaced the statement with read-then-write: `SELECT seats_available`, check it in Java, then `UPDATE ... SET seats_available = <value>`. Then 500 concurrent holds on 30 seats gave **199 winners**. Each writer overwrote the others' decrements (lost updates), and the `CHECK (seats_available >= 0)` never fired, because no value went negative. That's why the CHECK is the *last* line of defense, not the mechanism: it only stops the counter from going below zero, and it cannot detect overselling through lost updates.

## Holds
- **Create** inserts the hold row first (`ON CONFLICT (booking_id) DO NOTHING`), then decrements, all in one transaction.
  - A saga retry for the same booking returns the existing hold.
  - A concurrent retry blocks on the unique index until the first transaction ends, then finds the hold. The test runs 10 threads retrying one booking: the result is 1 hold and 1 decrement.
  - Sold out throws `SOLD_OUT` (409) and rolls back the insert, so failed attempts leave no rows.
  - A retry with a different bucket or quantity is `HOLD_CONFLICT`.
- **Confirm** is `WHERE status='ACTIVE' AND expires_at > now`. It returns false if the hold was swept, released or confirmed already, **or if it is past its TTL but not yet swept**. Without the `expires_at` guard, a late confirm would succeed or fail depending on when the sweeper last ran.
- **Release** is `ACTIVE -> RELEASED` plus seats back, in one transaction. A second release is a no-op returning false. A confirmed seat is sold, and release won't touch it.
- **Extend** moves `expires_at` to `min(now + d, hard_expires_at)`, and only for a live hold. The saga will extend before payment, so a hold cannot expire mid-payment, while the hard cap stops a stuck saga from keeping seats forever.
- **Lock order** is hold row, then bucket row, in create, release and the sweeper alike, so two of them can't deadlock on the pair.

## Isolation levels in one paragraph
- READ COMMITTED (Postgres's default) gives each *statement* a fresh snapshot. EvalPlanQual makes a single conditional UPDATE safe, as above.
- REPEATABLE READ would make the second updater fail with a serialization error instead of re-checking, so it would need a retry loop.
- SERIALIZABLE (SSI) catches read-then-write anomalies too, at the cost of aborts and retries under contention.
- Single-statement conditional updates are both the cheapest and the clearest choice here.

## Seat rows vs counters, and RBD
- **Counters** (chosen) are one row per (flight, cabin, fare class). A hold is one atomic decrement however many passengers there are.
- **Seat rows** would allow seat maps, but a 4-passenger hold must lock 4 rows, always in the same order to avoid deadlocks. Hot flights then contend on many rows.
- **Fare classes (RBD, reservation booking designators)** such as Q/M/Y are how airlines sell the same physical seats at different prices. Real revenue management moves seats between classes (nested inventory); here each class has a fixed allotment.

## Tests (`HoldServiceTest`, 8; real Postgres, Hikari pool 50, CyclicBarrier(50))
- 500 concurrent single-seat holds on a 30-seat bucket: exactly 30 win and 470 get SOLD_OUT. Afterwards `seats_available = 0`, there are 30 hold rows, and there are no invariant violations.
- A retry for the same booking is a no-op, including 10 concurrent retries. A changed quantity is `HOLD_CONFLICT`.
- Confirm happens once, and only for a live hold. Release returns seats exactly once.
- A hold past its TTL can't be confirmed before the sweep, and the invariant still holds because its seats are still counted as ACTIVE.
- After the sweep, confirm updates nothing and the seats are back.
- Extend stops at the hard cap.
- A random concurrent mix of create, release and confirm (200 bookings, quantities 1-4) ends with no invariant violations.

## Design choices and trade-offs
- **Optimistic vs pessimistic.** The conditional UPDATE is pessimistic at the row level: it waits on the row lock. The rest of the system is effectively optimistic, with no locks held across user think time or payment. A `version` column exists (`version = version + 1`) but nothing compares it yet; it is there for auditing and for a future optimistic edit path.
- **Expiry is enforced at confirm time, and seats are restored at sweep time.** Between those two moments, an expired hold's seats are unavailable but no longer confirmable. It's a small window of unsellable seats (sweeper latency, S17) in exchange for a single, deterministic decision point.
- **The hold is inserted before the decrement.** This costs one wasted insert, rolled back, per sold-out attempt. In return, the same-booking retry race is handled by the unique index rather than by application locking.
