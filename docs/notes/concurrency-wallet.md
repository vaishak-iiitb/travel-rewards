# Wallet concurrency: why row locks (S6)

Companion to `wallet-and-lots.md`, which covers the lock order, and `reservations-tcc.md`, which covers TCC. This note compares the concurrency-control options that ADR-08 chose between.

## The problem
A reserve reads the wallet balance, decides whether it's enough, then writes. Two concurrent reserves that each read "50 available" can both succeed. That is a **lost update**: the wallet goes negative, or a lot is decremented past zero.

Test: `ReservationServiceTest.twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty`. 200 threads start together from a `CyclicBarrier` against real Postgres, and exactly 50 must succeed.

## Options compared
| Approach | How it stops the race | Cost | Verdict here |
|---|---|---|---|
| **`SELECT ... FOR UPDATE` on the wallet row, then lots in FEFO order (chosen)** | The second transaction blocks until the first commits, then reads the new balance | Waiters queue per user. Contention is per wallet, so it's low in practice | Simple and correct. It never needs retries |
| Optimistic (`version` column + `UPDATE ... WHERE version = ?`) | The loser's update matches 0 rows and the caller retries | Retry storms exactly when contention is high, such as a burst of events for one user | Wins when conflicts are rare and transactions are long or remote |
| Conditional update only (`UPDATE wallet SET available = available - :n WHERE available >= :n`) | The check and the write are one atomic statement | Protects the aggregate, but not which lots were consumed | Enough for a plain counter. S16 uses it for seat buckets. Lots need row locks too |
| `SERIALIZABLE` isolation | Postgres SSI aborts one of the conflicting transactions | Every caller needs serialization-failure retry handling, and aborts are unpredictable | Wins for complex invariants across many rows that are hard to lock explicitly |
| Advisory lock per user (`pg_advisory_xact_lock(hash(user))`) | Mutual exclusion on a key, not a row | Hash collisions serialize unrelated users. Every code path must remember to take it | Used for the card *transaction* key (S9), where no row may exist yet to lock |
| Application-level lock (`synchronized`, Redis lock) | In-process or distributed mutex | Breaks across instances, or adds a lease-expiry failure mode | Never for money |

## Anomalies to name in an interview
- **Lost update:** two read-modify-write transactions, where the last write wins. Prevented by the row lock.
- **Write skew:** two transactions read overlapping data and write *different* rows, and the combination breaks an invariant. An example is two reserves each consuming a different lot while the total over-spends. Prevented because every wallet operation first locks the one wallet row, which serializes all operations on that user's lots.
- **Phantoms:** new lots inserted while a reserve runs. Credits also take the wallet lock first, so a reserve never sees a half-inserted lot.

## Deadlock avoidance
Every wallet operation acquires locks in the same order: card-txn advisory lock, then wallet row, then lot rows by `(expires_at, id)`. Two transactions with the same acquisition order cannot wait on each other in a cycle. Postgres would still detect and abort a deadlock (`40P01`). The S10 consumer treats that as transient and retries in-process with backoff.

## Design choices and trade-offs
- Pessimistic locking was chosen because rewards transactions are short and run in the local database, with no network call while the lock is held. The saga never holds a database lock across a remote call. It uses TCC reservations instead, which is the semantic-lock pattern.
- The `CHECK (available >= 0)` constraint stays as a last line of defence. If application logic ever regresses, the transaction fails instead of corrupting the balance.
