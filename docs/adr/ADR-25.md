# ADR-25 Testing: Testcontainers first

**Decision:** integration tests run against real Postgres, Kafka and Redis in Testcontainers. There is no H2 and no Kafka mock. Postgres locking, constraints, `SKIP LOCKED` and JSONB, and Kafka's redelivery semantics, are what the invariants depend on, and a substitute would hide them. Each layer has its tool:

| Layer | Tool here |
|---|---|
| Unit | JUnit 5 + AssertJ for pure logic: `Money`, the rule engine, `*Transitions` state machines, the saga decider |
| Integration | Testcontainers Postgres 16, Kafka (`cp-kafka:7.6.1`), Redis 7, plus `@ServiceConnection` |
| Concurrency | real threads + `CyclicBarrier` against Testcontainers, each with a recorded break-it check (the safeguard removed, the test seen failing, restored) |
| Contract | JSON Schema per event payload (`events-contract`) |
| Failure injection | the payment simulator's chaos knobs, process SIGKILL/SIGSTOP and `docker pause` in `e2e-tests` |
| Architecture | ArchUnit core (S25): one `ArchitectureTest` per module |
| Load | k6 (S26) |

**Deviation (S25): ArchUnit core, called from Jupiter tests, not the ArchUnit JUnit 5 engine.** With Spring Boot 3.5's JUnit Platform, the `archunit-junit5` engine (1.3.0 and 1.4.1) was discovered by Surefire but ran no rules: it reported "Tests run: 0", and a planted `Instant.now()` did not fail it. Each rule is therefore an `ArchRule` checked from a plain `@Test` against classes imported with `ClassFileImporter`. The rules and the failure messages are the same, and they run with the normal Jupiter engine. The rules: no wall-clock reads (`Instant.now()`, `LocalDate.now()`, `System.currentTimeMillis()`, `Clock.systemUTC()`, `Ids.newId()`); no `@Autowired` fields; no `jakarta.persistence`; `*Transitions` classes free of Spring and JDBC; no references to another service's packages; controllers never use `JdbcClient`; no package cycles. The cycle rule found a real cycle on its first run (booking `cache` <-> `flights`), which was fixed in a separate refactor commit.

**Optional items not taken:** Pact or Spring Cloud Contract (JSON Schema covers the event contracts, and the REST contracts are exercised end to end in `e2e-tests`); Toxiproxy (the chaos knobs and process signals cover the faults that matter); jqwik (the ledger is checked by the invariant checker after every e2e fault scenario instead).

See docs/testing-strategy.md.
