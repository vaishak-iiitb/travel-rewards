# Interview notes

| File | What |
|---|---|
| [s33-java-spring-db.md](s33-java-spring-db.md) | Java concurrency, modern Java, Spring, transactions, JPA (conceptual), Postgres, indexes and pooling, DS&A, testing |
| [s34-distributed-systems.md](s34-distributed-systems.md) | Kafka, delivery semantics, theory, saga/TCC/2PC, outbox and CDC, resilience, caching and sharding, API design, security, payments and travel domains |
| [s35-project-defense.md](s35-project-defense.md) | Every ADR argued both ways, what breaks at 100x, the six invariants, six failure walkthroughs |
| [s35-system-design.md](s35-system-design.md) | Ten design rehearsals with 30 follow-up questions |
| [s35-behavioural.md](s35-behavioural.md) | STAR stories drawn from things that happened while building this project |
| [resume.md](resume.md) | Resume bullets built from measured numbers only, the "what is simulated" statement, and the pitches |

The per-session design notes are in [`../notes/`](../notes/). The measured numbers are in [`../benchmarks.md`](../benchmarks.md). If a number isn't on that page, don't say it.

## Cheat sheet (one-liners)

- **Why saga, not 2PC?** The participants are REST services and a card gateway, and none of them can join a 2PC. 2PC also blocks if the coordinator dies after prepare. A saga trades isolation for availability and needs compensations. Here it is orchestrated, with state in `saga_instances`, and the pivot is ISSUE_TICKET.
- **How do you avoid a coin double-spend?**
  - Lock the user's wallet row (`FOR UPDATE`).
  - One reservation per booking (`booking_ref UNIQUE`).
  - The ledger has `UNIQUE (source_type, source_id)`, and `CHECK (available >= 0)`.
  - Test: 200 parallel reserves against a balance for 50 must give exactly 50 successes.
- **How do you avoid overselling?**
  - One conditional `UPDATE ... WHERE seats_available >= n` under the row lock, with `CHECK (seats_available >= 0 AND seats_available <= seats_total)`.
  - One hold per booking (`UNIQUE`).
  - The sweeper restores seats in the same transaction that expires the hold.
  - Tests: 500 concurrent holds on 30 seats must give exactly 30 winners, and the expiry-vs-confirm race is run 1000 times.
- **What if the payment call times out?** The outcome is unknown. Retry with the same idempotency key. Once retries are exhausted, and only before the pivot, compensate with a void by merchant ref, which is idempotent and leaves a tombstone.
- **Why an outbox?** A DB write and a Kafka send can't be made atomic. Writing the event in the same DB transaction gives at-least-once publication, and the consumers are idempotent.
- **Exactly-once?** Not delivery. It is an exactly-once *effect*: dedupe in the same transaction as the effect (`processed_messages`, ledger source key, Idempotency-Key).
- **Why no JPA?** Correctness here depends on explicit SQL (locks, `ON CONFLICT`, `SKIP LOCKED`, conditional updates). I know JPA, and I know when I'd choose it: CRUD-heavy domains with rich object graphs.
- **Why not H2?** It hides Postgres's locking and isolation behaviour, which is exactly what is under test.
- **What at 100x?** Measured first: the 10-connection booking pool and client polling saturated before the CPU did. After that come per-flight hot rows, the single outbox publisher, 6 partitions as the cap on consumer parallelism, and one Postgres for three databases. See `s35-project-defense.md`.
