# S33: Java, Spring and database fundamentals

Each topic follows the same eight parts:
1. plain explanation;
2. internals;
3. how this project uses it (with files);
4. alternatives and when each wins;
5. pitfalls;
6. five interview questions with model answers;
7. a snippet;
8. three gotchas.

File references are relative to the module source roots: `com.travelrewards.<module>...`. The system is simulated; the engineering is real.

---

## 1. Java concurrency and the memory model

**1. Plain.** Threads share memory. Without coordination, one thread may never see another's writes, or may see them in a surprising order. Java gives three tools: **atomicity** (only one thread at a time: `synchronized`, locks, CAS), **visibility** (a write becomes visible: `volatile`, locks, `final` fields after construction) and **ordering** (happens-before).

**2. Internals.**
- **The Java Memory Model** defines *happens-before*. An unlock happens-before every later lock of the same monitor. A volatile write happens-before every later read of that variable. `Thread.start` happens-before the started thread's actions, and a thread's actions happen-before another thread's successful `join` on it. Without a happens-before edge, the JIT and the CPU may reorder or cache.
- **`synchronized`** is a reentrant monitor; it is cheap when uncontended (thin locks) and inflates under contention. **`ReentrantLock`** adds `tryLock`, timeouts, interruptible waits, fairness and multiple `Condition`s.
- **`ConcurrentHashMap`** (Java 8+): a CAS insert into an empty bin, `synchronized` on the bin's head node otherwise, and bins that become trees when long. `computeIfAbsent` is atomic per key; `size()` is an estimate under concurrency.
- **`ExecutorService`** separates submission from execution. A bounded queue plus a rejection policy is backpressure.
- **`CompletableFuture`** composes asynchronous results. Completion happens-before the dependent stages.

**3. In this project.**
- `booking/cache/SingleFlight`: a `ConcurrentHashMap<String, CompletableFuture<T>>`. `putIfAbsent` elects one loader per key, and the others wait on the same future. This collapses a cache stampede within one JVM.
- `booking/config/BookingConfig.sagaKickoffPool`: a `ThreadPoolExecutor` with 4 threads, an `ArrayBlockingQueue(256)` and `AbortPolicy`. When it is full, `SagaKickoff` leaves the saga to the recovery runner (the overflow path S26 measured).
- Correctness across instances never relies on JVM locks. Every invariant lock is in Postgres (row locks, advisory locks), because there can be several instances.
- The concurrency tests use real threads released together by a `CyclicBarrier`, for example `ReservationServiceTest.twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty`.

**4. Alternatives.**
- `synchronized` for simple critical sections; `ReentrantLock` when you need `tryLock`, timeouts or conditions.
- `StampedLock` or `ReadWriteLock` for read-mostly data.
- Atomics (`LongAdder` for hot counters) instead of locks for a single variable.
- Actors or a single-writer queue when contention is high: serialise instead of locking.
- Database locks when the state is shared across processes.

**5. Pitfalls.**
- Check-then-act on a concurrent map: use `computeIfAbsent`.
- Double-checked locking without `volatile`.
- Holding a lock while doing I/O.
- Deadlock from inconsistent lock order: this project fixes the order as advisory lock, then wallet row, then lot rows.
- A `ThreadLocal` that leaks across pooled threads (MDC must be cleared).
- An unbounded executor queue, which hides overload until the heap is gone.

**6. Questions.**
- *What does `volatile` guarantee?* Visibility and ordering for that variable: a write happens-before subsequent reads. It does **not** make `count++` atomic, which is a read-modify-write; use `AtomicLong` or a lock.
- *`synchronized` vs `ReentrantLock`?* The same mutual exclusion and memory semantics. The lock adds `tryLock` with a timeout, interruptibility, fairness and several conditions, but you must unlock in `finally`. Prefer `synchronized` unless you need those.
- *How does `ConcurrentHashMap` avoid a global lock?* CAS on an empty bin, and otherwise a lock on that bin's head only. Readers don't lock, thanks to volatile reads of the nodes.
- *How do you size a thread pool?* CPU-bound: about the number of cores. I/O-bound: cores × (1 + wait/compute), then bound it by what is downstream. In S26, more saga threads did **not** help, because a pool of 10 database connections and bulkheads of 10 were the real limits (Little's Law).
- *What is a race you prevented here?* Two concurrent reserves on one wallet. They serialise on `SELECT ... FOR UPDATE` of the wallet row, and the test runs 200 threads against a balance for 50 and expects exactly 50 to succeed.

**7. Snippet** (the idea of `SingleFlight`):
```java
CompletableFuture<T> mine = new CompletableFuture<>();
CompletableFuture<T> existing = inflight.putIfAbsent(key, mine);
if (existing != null) return existing.join();       // someone else is loading
try { T v = loader.get(); mine.complete(v); return v; }
catch (RuntimeException e) { mine.completeExceptionally(e); throw e; }
finally { inflight.remove(key, mine); }              // remove only our own entry
```

**8. Gotchas.**
- *Is `Collections.synchronizedMap(m).putIfAbsent` atomic?* Yes, the default method synchronises on the mutex, but iterating the map still needs external synchronisation.
- *Why `remove(key, mine)` and not `remove(key)`?* So a slow finisher cannot remove a newer loader's entry.
- *Does `final` guarantee visibility?* Yes, for fields read after the constructor finishes, if `this` did not escape during construction.

---

## 2. Modern Java: records, sealed types, pattern matching, `java.time`, collections internals, GC

**1. Plain.**
- Records are transparent immutable data carriers.
- Sealed interfaces list their implementations, so a `switch` over them can be checked for exhaustiveness.
- `java.time` replaces the mutable, confusing `Date` and `Calendar`.

**2. Internals.**
- **Records** generate the canonical constructor, accessors, `equals`, `hashCode` and `toString`. A compact constructor validates.
- **`sealed ... permits`** together with `switch` pattern matching makes the compiler reject a switch that misses a case.
- **`HashMap`:** an array of bins; `hash ^ (hash >>> 16)`; resize at a 0.75 load factor; bins become trees at 8 entries once the table has 64 or more bins.
- **`equals` and `hashCode`:** equal objects must have equal hash codes. A mutable key breaks lookups.
- **Generics** are erased at runtime: no `new T()`, and `List<String>` and `List<Integer>` are the same class.
- **G1 GC** is the default: region-based and generational, with a pause-time goal. Most objects die young.
- **Virtual threads (JDK 21):** cheap threads mounted on carrier threads. Blocking I/O unmounts them. `synchronized` blocking pins the carrier in JDK 21; JDK 24 fixed most of that.

**3. In this project.**
- **Sealed types:** `RewardAction` (`RateBps`, `FlatCoins`, deserialised polymorphically from rule JSON), `clients/RemoteResult` (Ok, Rejected, Unavailable with `maybeExecuted`), `saga/StepResult`, `commons/idempotency/IdempotencyOutcome`.
- **Records** are used throughout: `Money(long minor, String currency)`, `EventEnvelope<T>`, request and response bodies. `CreateBookingRequest` overrides `toString()` to redact personal data (S24).
- **Time:** all of it comes from an injected `Clock` (`commons/time/TimeConfig`), and an ArchUnit rule forbids `Instant.now()` and its relatives (S25). Identifiers are UUIDv7 built from the clock (`commons/id/Ids`).
- **Virtual threads** are off. The reason, without a measurement, is in docs/notes/performance.md.

**4. Alternatives.**
- Lombok `@Value` (an extra tool) or hand-written classes (boilerplate) instead of records.
- Visitors instead of sealed types with pattern matching, on older Java.
- Joda-Time instead of `java.time` (legacy only).

**5. Pitfalls.**
- A record with a mutable component (a `List`) is not deeply immutable: copy it in the compact constructor (`List.copyOf`).
- `Optional` as a field or parameter: it is meant for return values.
- `Instant.now()` scattered through code makes it untestable.
- `LocalDateTime` for instants: there is no zone, so use `Instant` (or `ZonedDateTime` at the edges).
- Streams with side effects; `parallel()` on the common pool inside a server.

**6. Questions.**
- *Why records for DTOs?* Immutability and value semantics for free, and less code to get wrong. Jackson supports them natively.
- *What does sealing buy you?* Closed hierarchies: adding a `RemoteResult` variant fails compilation wherever a switch is not exhaustive, so every caller has to decide how to handle it.
- *How do you make time testable?* Inject `java.time.Clock` and use a mutable test clock. Here a `MutableClock` makes "refill after 60 s" and "the hold expires" run in milliseconds.
- *Why UUIDv7?* Time-ordered, so B-tree inserts are mostly appends: fewer page splits than random v4, and no central sequence.
- *What happens to a `HashMap` key mutated after insertion?* Its hash changes, so the entry sits in a stale bin and becomes unreachable through `get`. That is a memory leak and a logic bug.

**7. Snippet:**
```java
public sealed interface RemoteResult<T> {
  record Ok<T>(T value) implements RemoteResult<T> {}
  record Rejected<T>(int status, String code) implements RemoteResult<T> {}
  record Unavailable<T>(String why, boolean maybeExecuted) implements RemoteResult<T> {}
}
// switch (r) { case Ok<?> ok -> ...; case Rejected<?> no -> ...; case Unavailable<?> u -> ...; }
```
(Simplified: the real types carry more context.)

**8. Gotchas.**
- *Are records serialisable by default?* No: implement `Serializable` explicitly.
- *Is `Instant` affected by daylight saving time?* No: it is a UTC timeline point. Zones apply only when converting.
- *Can a record have instance fields beyond its components?* No: only static ones.

---

## 3. Spring core: DI, lifecycle, auto-configuration, filters, security chain, scheduling

**1. Plain.** Spring creates and wires objects (beans) for you. Boot adds opinionated auto-configuration, starts an embedded Tomcat, and externalises configuration.

**2. Internals.**
- **Bean lifecycle:** instantiate, inject, `@PostConstruct`, the proxy (AOP) is applied, in use, `@PreDestroy`.
- **Scopes:** singleton (the default), prototype, request, session.
- **Auto-configuration:** `@AutoConfiguration` classes guarded by `@ConditionalOnClass`, `@ConditionalOnMissingBean` and `@ConditionalOnProperty`. Your own bean wins.
- **Filters vs interceptors:** servlet filters run before `DispatcherServlet`, in `@Order`; MVC interceptors run around handler methods.
- **Spring Security** is a `FilterChainProxy` with ordered `SecurityFilterChain`s, matched by request path.

**3. In this project.**
- **Explicit `@Bean` factories** (`booking/config/BookingConfig`, `rewards/config/RewardsWiringConfig`) wire plain classes. The domain classes carry no Spring annotations: constructor injection only, which ArchUnit checks.
- **Filters by order:**
  1. Security, at -100.
  2. `UserIdMdcFilter`, at -99 (MDC `userId` from the token).
  3. `RateLimitFilter`, at -98 (it needs the authenticated subject).
- **Rewards' security chains:** one for `/api/**` (user tokens) and one for `/internal/**` (service tokens with scope `rewards:reserve`).
- **`@Scheduled` jobs:**
  - rewards (`jobs/RewardsJobs`): outbox every 200 ms, expiry every 1 min, sweeper every 30 s, reconciliation nightly;
  - booking (`jobs/BookingJobs`): hold sweep every 5 s, saga runner every 1 s, outbox every 500 ms;
  - payment: webhooks.

  Each job is safe to run on several instances (`SKIP LOCKED`, an advisory-lock leader).
- **Conditional switches:** `@ConditionalOnProperty` turns features off in tests (`*.ratelimit.enabled`, `*.jobs.enabled`).

**4. Alternatives.**
- Field injection (`@Autowired` on fields): hides dependencies and prevents `final`. Banned here.
- Interceptors instead of filters: when you need the handler method.
- Quartz or ShedLock instead of `@Scheduled`: when you need persistent schedules or a lock-based single runner. Here the jobs are idempotent and use database locks instead.

**5. Pitfalls.**
- Circular dependencies, which constructor injection exposes early: a good thing.
- A `@Scheduled` job running on N instances, N times.
- A prototype bean injected into a singleton is created once.
- `@ConfigurationProperties` validation that is not enabled.
- A filter registered twice: as a `@Component` and through a `FilterRegistrationBean`.

**6. Questions.**
- *How does auto-configuration decide?* Conditions on the classpath, on existing beans and on properties. Defining your own `JdbcClient` bean makes Boot's back off; rewards does exactly that.
- *Filter or interceptor for rate limiting?* A filter: it must run for every request, before the handler, and after authentication, so its order is -98.
- *How do you run a scheduled job safely on 3 instances?* Make it idempotent and claim work with `FOR UPDATE SKIP LOCKED`, or elect a leader with `pg_try_advisory_xact_lock` (the outbox publisher).
- *Why constructor injection?* Dependencies are explicit and `final`, tests can construct the class with fakes and no context, and cycles fail fast.
- *How does Spring Security validate a JWT here?* The resource server's `JwtDecoder` (RS256 only, issuer and audience validators, zero clock skew) uses the public key. Rewards signs; booking only verifies.

**7. Snippet:**
```java
@Bean FilterRegistrationBean<RateLimitFilter> rateLimitFilter(...) {
  var reg = new FilterRegistrationBean<>(new RateLimitFilter(limiter, rules, mapper, "booking"));
  reg.setOrder(RateLimitFilter.ORDER);   // -98: after security (-100) and UserIdMdcFilter (-99)
  reg.addUrlPatterns("/api/*");
  return reg;
}
```

**8. Gotchas.**
- *Is a singleton bean thread-safe?* Only if you make it so: one instance serves every request.
- *Does `@Order` on a `@Component` filter work?* Yes, but a `FilterRegistrationBean`'s order takes precedence for that registration.
- *Why does a test need `@AutoConfigureObservability`?* `@SpringBootTest` turns off metrics export by default, so `/actuator/prometheus` returns 404 without it (found in S24).

---

## 4. Transactions in Spring

**1. Plain.** A transaction makes a group of SQL statements all-or-nothing. Spring opens it, binds the connection to the thread, and commits or rolls back.

**2. Internals.**
- **`@Transactional`** works through a proxy. Calls from outside the bean go through it; **self-invocation** (`this.method()`) bypasses it.
- **Propagation:**
  - REQUIRED (the default) joins an existing transaction;
  - REQUIRES_NEW suspends it and opens a new one, on a new connection;
  - NESTED uses a savepoint.
- **Rollback:** by default on `RuntimeException` and `Error`, not on checked exceptions.
- **Isolation:** passed to the JDBC connection; Postgres defaults to READ COMMITTED.
- **`TransactionTemplate`:** the programmatic form, with the same semantics and visible boundaries.

**3. In this project.**
- **Programmatic transactions:** `TransactionTemplate` over `DataSourceTransactionManager` everywhere (`EarnService`, `ReservationService`, `HoldService`, `SagaOrchestrator`, `IdempotentExecutor`, `OutboxPublisher`, …). Nested templates on the same DataSource join the outer transaction. `EarnService` deliberately has no transaction of its own: it runs inside the card event handler's single transaction.
- **The saga never holds a transaction across a remote call:** claim (a transaction), the step outside any transaction, then record (a transaction with a version guard).
- **Savepoints:** `IssueTicketStep` generates the PNR under a savepoint, so a unique-key collision retries without losing the transaction. The break-it without the savepoint is recorded in S21.
- **Atomic event writes:** `CardTransactionEventHandler` does dedupe insert, state transition, earn or clawback, and the outbox row in **one** transaction. On out-of-order events it calls `setRollbackOnly()`, so the event stays retryable.

**4. Alternatives.**
- Declarative `@Transactional`: less code, but invisible boundaries and the self-invocation trap.
- JTA/XA for several resources: avoided. The outbox replaces "database + Kafka" atomicity.

**5. Pitfalls.**
- Self-invocation.
- `@Transactional` on a private method.
- Catching an exception inside the transaction and continuing ("Transaction silently rolled back because it has been marked as rollback-only").
- Long transactions holding locks during HTTP calls.
- REQUIRES_NEW exhausting the pool (two connections per call).
- Assuming `readOnly=true` prevents writes: it is only a hint.

**6. Questions.**
- *Why programmatic transactions here?* The boundaries are the correctness argument: claim, step, record. Seeing them in the code beats annotations on proxies. They are also easy to put in tests.
- *How do you write to the database and Kafka atomically?* You don't: write an outbox row in the same transaction, and publish it afterwards (at-least-once).
- *REQUIRED vs REQUIRES_NEW?* Join, or suspend and start fresh. REQUIRES_NEW suits audit logs that must survive a rollback, and costs a second connection.
- *What isolation level do you use?* READ COMMITTED, plus explicit row locks and conditional updates where an invariant needs them. SERIALIZABLE would need retry loops everywhere.
- *How do you keep a duplicate event from committing half its effect?* The dedupe insert is the first statement in the same transaction. Either everything commits, or nothing does and the event is retried.

**7. Snippet:**
```java
tx.execute(status -> {
  if (!processed.tryInsert(CONSUMER, eventId)) return DUPLICATE;   // dedupe in the same tx
  repo.lockTransactionId(externalTxnId);                           // advisory lock
  var d = TxnTransitions.decide(current, type);                    // pure
  if (d.result() == OUT_OF_ORDER) { status.setRollbackOnly(); return RETRY; }
  ...earn / clawback, outbox.append(...)
});
```

**8. Gotchas.**
- *Does a checked exception roll back?* Not with `@Transactional` by default (use `rollbackFor`). `TransactionTemplate`'s callback cannot throw checked exceptions; it rolls back on any `RuntimeException` or `Error` that escapes it.
- *Is `@Transactional` on an interface method honoured?* For interface-based proxies only. Put it on the class.
- *What does NESTED need?* JDBC savepoint support, and a DataSource transaction manager rather than JTA.

---

## 5. JPA, conceptually (this project uses JDBC on purpose)

**1. Plain.** JPA maps tables to objects and tracks changes, so you rarely write SQL.

**2. Internals.**
- **The persistence context** (first-level cache) is an identity map per transaction. Dirty checking compares snapshots at flush time.
- **Lazy associations** use proxies, which need an open session.
- **`@Version`** gives optimistic locking.
- **`persist` vs `merge`:** `persist` makes a new instance managed; `merge` copies a detached instance's state onto a managed one and returns the managed one.

**3. In this project.** No JPA, and the ArchUnit rule `noJpa` guards that (ADR-03). The correctness *is* the SQL: `UPDATE ... WHERE seats_available >= :n`, `ON CONFLICT DO NOTHING`, `FOR UPDATE SKIP LOCKED`, advisory locks.

**4. When JPA wins.** CRUD-heavy domains with rich graphs and little contention, where the team knows JPA well. Admin back-offices.

**5. Pitfalls.**
- N+1 queries: fix with fetch joins or entity graphs.
- `LazyInitializationException`.
- Open-session-in-view hiding queries in the view layer.
- Bulk updates that bypass the persistence context.
- `equals` and `hashCode` on a generated id.

**6. Questions.**
- *What is N+1?* One query for a list, then one more query per element for a lazy association. Fix it with `JOIN FETCH`, an entity graph or batch fetching.
- *Optimistic vs pessimistic locking in JPA?* `@Version` checks at flush (throwing `OptimisticLockException`); `LockModeType.PESSIMISTIC_WRITE` issues `SELECT ... FOR UPDATE`.
- *Why not JPA here?* `SKIP LOCKED`, conditional decrements and advisory locks are first-class in SQL and awkward in JPA, and dirty checking hides writes that matter for the invariants.
- *What is the first-level cache?* A per-transaction identity map: within one transaction you get the same instance for the same id.
- *`merge` vs `persist`?* See internals. `merge` returns the managed copy; the argument stays detached.

**7. Snippet** (the N+1 fix):
```java
@Query("select b from Booking b join fetch b.passengers where b.userId = :u")
List<Booking> withPassengers(UUID u);
```

**8. Gotchas.**
- *Does `@Transactional(readOnly = true)` stop dirty checking?* Hibernate skips the flush for read-only sessions, but it is not a security boundary.
- *Does `findById` hit the database twice in one transaction?* No: the first-level cache answers.
- *What does `saveAll` in a loop do without batching configured?* One INSERT per entity.

---

## 6. Postgres: isolation, MVCC and locking

**1. Plain.** Many transactions run at once. Isolation decides what each one sees, and locks decide who waits.

**2. Internals.**
- **MVCC:** each row version carries `xmin` and `xmax`. Readers never block writers, and the reverse holds too. An UPDATE writes a new row version, and the old one becomes dead (vacuum reclaims it).
- **Isolation levels:**
  - READ COMMITTED (the default): each statement sees a fresh snapshot.
  - REPEATABLE READ: one snapshot per transaction; a write conflict aborts the transaction.
  - SERIALIZABLE: SSI detects dangerous structures and aborts one transaction.
- **Anomalies:** dirty read (impossible in Postgres), non-repeatable read, phantom, lost update, write skew.
- **Row locks:** `FOR UPDATE`, `FOR NO KEY UPDATE`, `FOR SHARE`, plus `NOWAIT` and `SKIP LOCKED`.
- **Advisory locks:** keyed by a bigint, either session or transaction scoped.
- **Deadlock detection** aborts one victim after `deadlock_timeout`.

**3. In this project.**
- **Wallet:** `FOR UPDATE` on the wallet row, then the lots in FEFO order (`rewards/wallet`).
- **Card events:** `pg_advisory_xact_lock(hashtextextended(external_txn_id))` serialises them, even before the row exists (`txn/CardTransactionRepository`).
- **Seats:** a conditional decrement on `fare_buckets` (`inventory/FareBucketRepository`). The UPDATE takes the row lock and re-checks the condition after waiting, so there is no oversell under READ COMMITTED.
- **Sweepers and the outbox:** `FOR UPDATE SKIP LOCKED`, so several instances share the work.
- **The saga claim:** an optimistic version plus a lease (`WHERE id = :id AND version = :v AND next_retry_at <= :now`).

**4. Alternatives.**
- SERIALIZABLE everywhere: correct by construction, but every path needs a retry loop.
- Optimistic versioning: good under low contention, but it causes retry storms on hot rows.
- Application or Redis locks: not durable, and wrong across failures.

**5. Pitfalls.**
- Read-then-write without a lock (a lost update).
- Inconsistent lock order (deadlock).
- Long transactions holding locks or snapshots, which blocks vacuum and bloats tables.
- `SKIP LOCKED` used for exact counts: it skips rows.
- Advisory-lock hash collisions: harmless here, since they only add waiting, but worth naming.

**6. Questions.**
- *How does `UPDATE ... WHERE seats_available >= n` prevent oversell under READ COMMITTED?* The UPDATE locks the row. A concurrent updater waits, then **re-evaluates the WHERE clause** against the newly committed version (EvalPlanQual). If the seats are gone, it updates 0 rows, and 0 rows means sold out.
- *What is write skew and would you see it here?* Two transactions read overlapping data and write different rows, together breaking a rule. This design avoids it by locking the one row that represents the invariant (the wallet, the bucket) instead of relying on snapshot reads.
- *When `SKIP LOCKED`?* For work queues (holds to expire, outbox rows), where any free row will do.
- *Why an advisory lock for card events?* The first event for a transaction has no row to lock yet. An advisory lock on its external id serialises the "does it exist?" check.
- *What happens on a deadlock?* Postgres aborts one transaction with 40P01. The fix is a consistent lock order, which this design fixes for coin operations (advisory, then wallet, then lots).

**7. Snippet:**
```sql
UPDATE fare_buckets SET seats_available = seats_available - :n, version = version + 1
WHERE id = :id AND seats_available >= :n;          -- 1 row: held; 0 rows: sold out
```

**8. Gotchas.**
- *Does `SELECT ... FOR UPDATE` block plain SELECTs?* No: MVCC readers don't wait.
- *Is REPEATABLE READ in Postgres the same as in the SQL standard?* It is stronger: it prevents phantoms (it is snapshot isolation), but still allows write skew.
- *Does a CHECK constraint replace the conditional update?* It backs it up (`seats_available >= 0`). Without the WHERE, a second transaction would fail with an error instead of getting a clean "sold out".

---

## 7. Postgres: indexes, plans, pagination, pooling, migrations

**1. Plain.** Indexes make lookups fast at a write cost. Plans show what the database will actually do.

**2. Internals.**
- **B-tree indexes:** a composite index serves its leftmost prefix. A **partial** index (`WHERE ...`) indexes only the hot subset; a **covering** index (`INCLUDE`) allows index-only scans.
- **`EXPLAIN (ANALYZE, BUFFERS)`** shows real time and buffer hits.
- **Vacuum** reclaims dead row versions; autovacuum thresholds scale with table size.
- **Keyset pagination** (`WHERE (created_at, id) < (:c, :i) ORDER BY ... LIMIT n`) stays fast at any depth. OFFSET scans and discards rows.
- **`ON CONFLICT`** makes an insert idempotent; **`RETURNING`** saves a round trip.
- **`CREATE INDEX CONCURRENTLY`** avoids a write lock, but cannot run inside a transaction.

**3. In this project.**
- **Partial indexes:**
  - `idx_saga_due` on `saga_instances(next_retry_at) WHERE state NOT IN ('CONFIRMED','COMPENSATED')`: the recovery runner's query takes 0.66 ms at 24k sagas (measured in S26);
  - `idx_res_expiry` on RESERVED reservations.
- **Keyset indexes** for statements and history (rewards V005). Booking history uses `(user_id, created_at DESC, id DESC)` with opaque cursors.
- **An index test:** `FlightSeederTest` checks that the search query uses its index (EXPLAIN).
- **HikariCP:** 10 connections per service. S26 measured 15 borrows per booking at a 4.9 ms average hold, and saw the pool saturate under overload.
- **Flyway** migrations `V00N__*.sql` per service. Applied migrations are never edited; there are forward fixes only.

**4. Alternatives.**
- OFFSET paging for small, bounded admin lists.
- Hash indexes (equality only), GIN for JSONB or arrays, BRIN for huge append-only time series.
- PgBouncer in transaction mode when there are many instances.

**5. Pitfalls.**
- Composite index order that doesn't match the query.
- A function on an indexed column (`lower(email)` without an expression index).
- `COUNT(*)` on big tables for every page.
- Index bloat after mass updates.
- A migration that locks a big table (adding a column with a volatile default in old versions, or a non-concurrent index).
- A pool bigger than the database can use.

**6. Questions.**
- *Why keyset over OFFSET?* O(log n) per page whatever the depth, and stable under concurrent inserts. OFFSET re-reads and discards rows and skips or duplicates them when data moves.
- *How do you check that an index is used?* `EXPLAIN (ANALYZE, BUFFERS)`, with realistic data and statistics (`ANALYZE`). This project asserts it in a test.
- *How do you size a Hikari pool?* Start near cores × 2 for the database. Then pool ≥ borrow rate × hold time × a burst factor, all measured: S26 found about 2.9 connections busy on average at 40 bookings/s. Keep the sum over all instances below `max_connections`.
- *How do you add an index to a hot table?* `CREATE INDEX CONCURRENTLY`, in its own non-transactional migration. Check for an invalid index on failure.
- *What does `ON CONFLICT DO NOTHING RETURNING id` return on a conflict?* No row, so the caller knows it was a duplicate (the dedupe pattern used here).

**7. Snippet:**
```sql
SELECT id FROM saga_instances
WHERE state NOT IN ('CONFIRMED','COMPENSATED') AND next_retry_at <= now()
ORDER BY next_retry_at LIMIT 50;     -- Index Scan using idx_saga_due (partial)
```

**8. Gotchas.**
- *Does a partial index help a query whose WHERE doesn't imply the index predicate?* No: the planner must be able to prove the implication.
- *Is `COUNT(*)::int` needed?* JDBC returns `bigint` as a `Long`. The cast keeps the mapping simple; the rule is in CLAUDE.md.
- *Why bind `Timestamp` and not `Instant`?* PgJDBC's java.time support covers `LocalDateTime` and `OffsetDateTime`, but not `Instant` as a `setObject` parameter, so `Timestamp.from(instant)` is explicit and portable (a project rule).

---

## 8. Data structures and algorithms tied to the project

| Problem | Structure / algorithm | Where |
|---|---|---|
| Rate limiting | Token bucket: tokens = min(b, tokens + Δt·r); O(1) state per key; atomic through Lua | `commons/ratelimit`, `token_bucket.lua` |
| Spend velocity (not built) | Sliding-window counter or log: a sorted set per key, trimmed by time | ADR-22 |
| Search cache | Cache-aside with a TTL plus jitter (avoids synchronised expiry) and single flight | `flights/FlightSearchService`, `cache/SingleFlight` |
| Coin expiry | Lots ordered by `expires_at` (a priority queue in SQL: `ORDER BY expires_at, id`) | `wallet` |
| Effective-dated rules | Interval checks on `[effective_from, effective_to)` | `rules/RuleEngine` |
| PNR | Crockford base32 (no I, L, O, U), 6 characters, random, retried on a unique collision | `saga/steps/PnrGenerator` |
| Saga | A finite state machine as a pure transition table (29 rows tested) | `saga/SagaTransitions` |
| Retry | Exponential backoff with equal jitter, capped | `saga/SagaBackoff` |
| LRU (asked often) | `LinkedHashMap(accessOrder = true)` with `removeEldestEntry`, or a hash map plus a doubly linked list | (not used: Redis expires by TTL) |

**Questions.**
- *Implement a token bucket.* Keep (tokens, lastTs). On each request, refill by elapsed × rate, cap at capacity, then take one token if there is one, else compute the wait as (1 − tokens) / rate. For a distributed limit, do it atomically in Redis (Lua). Never trust a clock that goes backwards; this project ignores negative elapsed time.
- *Why jitter on a TTL?* Keys cached at the same moment would otherwise expire together and stampede the database.
- *Why Crockford base32 for PNRs?* No ambiguous characters when read aloud or typed, and 32^6 ≈ 1.07 billion codes. Collisions are handled by a unique constraint and a retry.
- *Fixed window vs sliding window vs token bucket?* Fixed lets twice the limit through at a boundary; sliding is exact or approximate but has no explicit burst; the token bucket allows bursts by design.
- *How would you find lots to consume for N coins?* Walk them in `expires_at` order until N is covered: O(lots touched), with the rows locked.

---

## 9. Testing

**1. Plain.** Tests prove behaviour. Here they prove **invariants** under concurrency and failure, not line coverage.

**2. Internals.**
- **The pyramid:** many unit tests, fewer integration tests, few end-to-end tests.
- **Test doubles:** a fake (a working simplified implementation), a stub (canned answers), a mock (verifies interactions).
- **Testcontainers:** real dependencies in Docker per test class.
- **Property-based testing:** generated inputs checked against invariants.
- **Contract tests:** each side checks a shared contract.

**3. In this project** (docs/testing-strategy.md):
- **Unit:** pure transition tables (`SagaTransitionsTest`, `TxnTransitionsTest`, `PaymentTransitionsTest`), `MoneyTest`.
- **Integration:** Testcontainers Postgres, Kafka and Redis, never H2.
- **Concurrency:** a `CyclicBarrier` with real threads, and a **break-it** check for every safeguard.
- **Crash consistency:** an `Error` thrown around a step (`SagaRecoveryTest`).
- **Contracts:** event JSON Schemas.
- **e2e:** the real jars as processes with `kill -9`, SIGSTOP, chaos and a paused Kafka, plus a cross-database invariant checker that has its own break-it suite (`E99`).
- **Architecture:** ArchUnit (S25).
- **Load:** k6 (S26).

**4. Alternatives.** Mock-heavy unit tests (fast, but they prove little about SQL and locking). H2 (fast, but it lies about Postgres). Pact (good for many teams; JSON Schema is enough here).

**5. Pitfalls.**
- Flaky tests from wall-clock sleeps: poll with a deadline instead.
- Shared containers and global counts: assert on your own rows.
- Tests that cannot fail. S25 found an ArchUnit setup that ran 0 rules; only a planted violation showed it.

**6. Questions.**
- *How do you test a race?* Start N threads behind a `CyclicBarrier` with as many parties as pool connections, run the operation, assert the invariant (exactly k winners), repeat it (×200, ×1000), then remove the safeguard and check that the test fails.
- *Why Testcontainers over H2?* Locking, isolation, `SKIP LOCKED`, JSONB and constraint behaviour are what is being tested, and H2 differs on all of them.
- *How do you test a crash halfway through a saga?* Throw an `Error` between the effect and the record (the orchestrator catches only `RuntimeException`), then let a fresh runner resume, and assert the outcome is exactly-once. In e2e, `kill -9` the real process at a logged step.
- *Mocks vs fakes?* Fakes at boundaries that are tested elsewhere (`FakeRewards` and `FakePayments` in the saga tests; the HTTP adapters have their own WireMock tests). Mocks only to verify interactions that matter.
- *What is a break-it check?* Removing the safeguard to see the test fail, which proves the test can detect the bug it claims to.

**7. Snippet:**
```java
CyclicBarrier barrier = new CyclicBarrier(threads);
for (int i = 0; i < threads; i++) pool.submit(() -> { barrier.await(); return service.reserve(...); });
// assert: exactly 50 of 200 succeeded; wallet == lots == ledger
```

**8. Gotchas.**
- *Why must the barrier's parties equal the pool size?* With more threads than connections, the extra threads queue for a connection and the "simultaneous" start is lost.
- *Why might a Testcontainers test pass locally and fail in CI?* Docker resources and timing. Use polling waits, and never use fixed ports.
- *Does 100% coverage mean correct?* No: coverage counts executed lines, not checked invariants.
