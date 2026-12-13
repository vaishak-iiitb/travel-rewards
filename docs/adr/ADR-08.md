# ADR-08 Wallet concurrency: pessimistic row lock, fixed lock order

**Decision:** Every coin mutation takes `SELECT ... FOR UPDATE` on the user's `coin_wallets` row, then the lot rows. Contention exists only per user, so a per-user row lock is simple and cheap, and it needs no retry logic. Locks are always taken in the order card-transaction advisory lock, then wallet row, then lot rows, so coin operations cannot deadlock. Two more locks follow the same rule:
- card events for one transaction serialise on `pg_advisory_xact_lock` of the transaction's external id (ADR-14);
- reservations on one booking reference serialise on an advisory lock of the reference.

Proven by `ReservationServiceTest.twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty`: 200 threads behind a `CyclicBarrier`, exactly 50 succeed. The break-it check is recorded in its commit. The wait time is visible as the `rewards.wallet.lock.wait` timer (S24).

**Chosen over:**
- Optimistic versioning: retry storms under contention, and lot consumption spans many rows.
- `SERIALIZABLE`: serialization failures need retries everywhere.
- Advisory locks as the wallet lock: invisible in the schema.
- `synchronized` or a Redis lock: not safe across instances or crashes.

**When the alternative wins:** read-mostly rows with rare conflicting writes, where optimistic locking avoids holding locks. Very hot single rows, such as one global counter, where sharding the counter or queueing writes beats any lock.

See docs/notes/concurrency-wallet.md.
