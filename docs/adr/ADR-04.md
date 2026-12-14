# ADR-04 Database: PostgreSQL, one database per service

**Decision:** PostgreSQL 16 with one database per service: `rewards_db`, `booking_db` and `payment_db`. Locally they live in **one Postgres instance** to save memory (`ops/postgres/init.sql` creates the three databases). They are still logically separate:
- no cross-database queries;
- no shared tables;
- each schema owned by its own service's Flyway migrations.

Services talk only over HTTP and Kafka, and the ArchUnit rule `noOtherServiceCode` (S25) enforces it at the code level. Postgres features relied on: row locks, `SKIP LOCKED`, advisory locks, partial and unique indexes, `CHECK` constraints, triggers (the append-only `saga_step_log`), JSONB (rule conditions, outbox payloads) and MVCC.

**Chosen over:**
- One shared schema: easy joins, but hidden cross-service transactions and coupling.
- MySQL: no partial indexes, which several designs here use (`idx_saga_due`, `idx_res_expiry`).
- A document or key-value store: the ledger and the inventory need multi-row ACID and constraints.

**When the alternative wins:** a single team with a single deployable, where one schema with foreign keys across modules is simpler. Read-heavy, very-high-scale key-value access patterns, where DynamoDB or Cassandra fit better than a relational store.

**Consequence:** cross-service consistency is the saga's job (ADR-15), and checking it needs a cross-database checker: the e2e suite's `Invariants`, and the manual queries in docs/benchmarks.md.
