# ADR-03 Persistence access: Spring JdbcClient + Flyway

**Decision:** All persistence uses Spring's `JdbcClient` with hand-written SQL and explicit `RowMapper`s. There is no JPA. Schemas are owned by Flyway migrations (ADR-29). The correctness of this system *is* its SQL:
- conditional decrements (`UPDATE fare_buckets SET seats_available = seats_available - :n WHERE seats_available >= :n`);
- `INSERT ... ON CONFLICT DO NOTHING` for dedupe and idempotency;
- `FOR UPDATE` and `FOR UPDATE SKIP LOCKED`, and `pg_advisory_xact_lock`;
- `RETURNING`.

Explicit SQL makes every lock and every condition visible in review. The ArchUnit rule `noJpa` (S25) keeps `jakarta.persistence` out.

**Chosen over:**
- JPA/Hibernate: it hides SQL, and locking or conditional updates fight its dirty checking. It also brings N+1 and lazy-loading traps.
- jOOQ: type-safe SQL, but code generation and one more tool to explain.
- MyBatis: SQL in XML, with less in common with the rest of the Spring stack.

**When the alternative wins:** CRUD-heavy domains with rich object graphs and little concurrency control (back-office admin, catalogues), where JPA's mapping saves real code. Also teams that want compile-time checked SQL across a large schema: jOOQ.

**Costs accepted:** row mappers and binding rules by hand. These were learned the hard way: `rs.getObject(..., UUID.class)`, binding `java.sql.Timestamp` rather than `Instant`, and `COUNT(*)::int`, all recorded in CLAUDE.md.

See docs/notes/reliability-primitives.md and docs/notes/inventory-concurrency.md.
