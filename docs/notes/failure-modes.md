# S23: the end-to-end failure-injection suite

The unit and integration tests prove each piece against Postgres, with fakes or WireMock standing in for the other services. S23 proves the **system**: the real rewards-service, booking-service and payment-simulator talk to each other over HTTP and Kafka while faults are injected. After every scenario, the six invariants are checked against all three databases. The catalog of failure modes this covers is [docs/failure-modes.md](../failure-modes.md). A kept run is [docs/e2e-report.md](../e2e-report.md).

## How it runs

`make e2e` builds the jars, then runs the `e2e-tests` module (Maven profile `e2e`, so the normal `mvn verify` does not run it):

- **Infra:** Testcontainers Postgres (the three databases from `ops/postgres/init.sql`), Kafka (cp-kafka 7.6.1) and Redis, started once per JVM.
- **Services:** each built jar is started as its own `java -jar` process on a free port, with fresh RS256 keys under `e2e-tests/target/e2e/keys`. Booking gets shorter saga timings (lease 5 s, backoff 250 ms up to 2 s, 10 attempts before compensating, runner every 250 ms); everything else uses the services' defaults. Logs go to `e2e-tests/target/e2e/logs/<service>-<n>.log`, a new file per (re)start.
- **Clients:** the suite uses only the public and operator HTTP APIs, plus JDBC reads (and, in E99, deliberate writes) on each database. Coins are earned the real way: the spend-simulator publishes card transactions, and the rewards consumer credits them.

## Faults, and how they are injected

| Fault | How |
|---|---|
| A crash | `kill -9` of the service process (`Process.destroyForcibly`): no shutdown hooks, and in-flight work is lost |
| A hang | `kill -STOP`: the kernel still accepts connections but nothing answers, so callers hit their read timeouts; `kill -CONT` resumes it |
| Holding a step in flight | freeze the service the step calls, or add payment latency (`latency_ms`). The saga step log in booking_db shows when the step has started, so a kill lands exactly at that step |
| Lost response (timeout after success) | payment chaos `drop_response_pct`: the effect commits and the response is held past booking's read timeout |
| Gateway errors and declines | payment chaos `error_pct`, `decline_pct` (seeded) |
| Kafka outage | `docker pause` on the broker container |
| Contention | 10 threads behind a `CyclicBarrier` posting bookings for 3 seats, with coins for only 2 |

## The invariant checker

`Invariants.assertAll` first waits until no saga is in flight. It then runs one query per invariant, each of which must return nothing:

1. **Inventory:** per bucket, `seats_available >= 0` and `available + ACTIVE + CONFIRMED holds = total`.
2. **Ledger:** every journal balances.
3. **Wallet:** `available = sum(lot remaining)`, `reserved = sum(RESERVED reservations)`, `available + reserved = ledger balance`, and both are non-negative.
4. **Idempotency:** at most one reservation per `booking_ref`, one payment per `merchant_ref`, and exactly one outcome event per booking.
5. **Saga:** no booking left PENDING. A CONFIRMED booking has a CONFIRMED hold, a PNR, one ticket per passenger, a COMMITTED reservation for exactly `coins_used` and a CAPTURED payment for exactly `cash_paise`. A FAILED booking has no ACTIVE or CONFIRMED hold, no RESERVED or COMMITTED reservation, no AUTHORIZED or CAPTURED payment and no tickets. No reservation or payment exists for a booking that does not exist.
6. **Money:** every money column in the three schemas is `bigint`.

The cross-service checks join the three databases in memory, keyed by the booking id (which is also `booking_ref` and `merchant_ref`).

**Break-it for the checker:** `E99InvariantCheckerSelfTest` corrupts one thing at a time and expects the checker to name it:
- a seat count drifts;
- a wallet disagrees with its lots and ledger;
- a confirmed booking's payment is set back to AUTHORIZED;
- a second outcome event is inserted.

All four were caught, then put back.

## Results

[e2e-report.md](../e2e-report.md) records the run: 19 tests passed, with every invariant holding after every scenario. Two crash scenarios accept either outcome, because rewards or payment can come back before or after booking gives up: rewards killed mid-reserve, and payment killed mid-authorize. Both ended CONFIRMED in that run. The FAILED path of the same race is covered deterministically by the rewards-down outage scenario.

Nothing in S23 needed a code fix. The faults found while building S17-S22 (the pivot replay check, the PNR savepoint, the post-pivot no-compensation rule) had already been fixed and break-it tested at the integration level. The e2e suite confirms that they hold with real processes, real HTTP timeouts and real Kafka.

## Design choices and trade-offs

- **Processes, not one JVM.** Running the three Spring Boot apps in one test JVM would clash: each has its own `application.yml` and `db/migration` at the classpath root, and a "crash" there would be a simulated `close()`, not a lost process. Real processes give real `kill -9` and real hangs, at the cost of about 10 s of JVM start-up per restart.
- **SIGSTOP and payment latency instead of Toxiproxy.** Freezing the callee holds a step open at a known point, and the payment simulator already has seeded chaos knobs. That covers hangs, timeouts after success, errors and declines with no extra container or dependency. Toxiproxy would add network-level faults (packet loss, bandwidth) that no scenario here needs yet.
- **Assert the outcome only where it is deterministic.** When the killed service is the one being called, whether booking gives up first depends on restart time. Those tests assert consistency (invariants and no orphans) rather than a specific ending. A test that sometimes wants CONFIRMED and sometimes FAILED would just be flaky.
- **Shorter saga timings in e2e.** Production defaults (backoff to 5 min, a 30 s lease) would make a crash scenario take minutes. The timings are configuration, and the logic under test is the same.
- **A separate Maven profile.** The suite needs built jars and takes a few minutes, so it is not part of `mvn verify` (what CI runs per push). It is meant for `make e2e` before a release or a demo.
- **The suite does not depend on any project module.** It talks HTTP and SQL only, so it tests the contract the services expose rather than their internals, and a refactor that keeps behaviour cannot break it.
