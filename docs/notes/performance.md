# S26: Load testing and performance

The numbers are in docs/benchmarks.md, with the machine, the date and the commands. This note covers the method, the reasoning behind it, and how to read the results. Everything measured is a simulation (flights, card payments, coins).

## What was built
- `load-tests/` (k6):
  - `search.js` searches a random route and date (330 cache keys).
  - `create-booking.js` posts one booking per iteration and, unless `POLL=0`, polls it to its end. It counts confirmed, failed, unfinished, sold-out and insufficient-coins outcomes separately.
  - `lib/common.js` holds the scenarios (smoke, ramp, spike, soak, constant) and the thresholds.
- `scripts/`:
  - `services.sh start|stop` starts the three jars under profile `loadtest` and stops only its own PIDs;
  - `loadtest-prepare.sh` creates test users and earns them coins through Kafka;
  - `saga-latency.sh` computes server-side saga percentiles from booking_db;
  - `bench-spend.sh` measures consumer throughput from `processed_messages`.
- Spring profile `loadtest` (rewards, booking) raises the rate limits. Booking gains `booking.search.cache-enabled` (default true; `false` only for the benchmark), with a unit test.
- The CI job `load-smoke` runs both scripts in smoke mode against the real jars.

## Little's Law, applied
L = λ × W: the number of requests in the system equals the arrival rate times the time each spends inside. It needs no assumptions about distributions, and it explains most of what the benchmarks showed.
- **Kick-off pool.** 4 threads (L) at about 45 ms per saga server-side (W, measured at 10-40/s) bound saga throughput at λ = L / W ≈ 89/s. Under load W grows, because the steps compete for CPU, connections and the downstream services. Throughput stopped keeping up between 40 and 60/s. If all sagas went through the pool, that implies an effective per-saga time of about 4/60 to 4/40 s, so 67-100 ms.
- **Queues turn overload into latency, not throughput.** At 60/s offered and roughly 20/s finished, the backlog grows by about 40 per second. W is then the queue length divided by the service rate, which is why the saga p95 went from 178 ms at 40/s to 84 s at 60/s. The bounded kick-off queue (256) is the right shape; the problem is that its overflow path, the recovery runner, is serial.
- **Connection pools.** Booking measured about 15 borrows per booking, held 4.9 ms on average. At 40 bookings/s that is 40 × 15 × 4.9 ms ≈ 2.9 connections busy on average, out of 10. That is comfortable on average, but borrows arrive in bursts. When something holds connections longer, such as many concurrent GET polls during overload, the pool saturates: 10/10 active and 200 waiting was observed.

## Sizing a connection pool
- **Start from the database, not the thread count.** Postgres does work only on cores and disk. The usual starting point is (cores × 2) + effective spindles: about 10-20 for a laptop database, shared by **all** services and instances. More connections than that add context switching and lock contention, not throughput.
- **Then check with Little's Law using measured numbers:** pool ≥ (borrows per second) × (average hold time) × a headroom factor for bursts. Read `hikaricp_connections_usage_seconds`, `_acquire_seconds` and `hikaricp_connections_pending` (all three are exported since S24).
- **Hold connections only for SQL.** The saga is designed not to hold a connection across a remote call: it claims, runs the step outside any transaction, then records. The measured average hold was 4.9 ms. The maximum was 535 ms, which may be a GC pause or a step that does hold a connection; it was not traced. Short holds are consistent with 10 connections carrying 40 bookings/s. A design that held a connection through an HTTP call would need the pool to be as large as the number of concurrent remote calls.
- **Pools multiply.** 3 services × N instances × pool size must stay under Postgres's `max_connections` (100 by default) with room for administration. Past that, use PgBouncer in transaction mode.

## Virtual threads (`spring.threads.virtual.enabled=true`): not measured here
- **What they fix:** blocking I/O no longer pins an OS thread, so Tomcat can hold thousands of concurrent requests cheaply.
- **What they do not fix:** the pools behind them. With virtual threads, 1000 concurrent requests still queue for 10 Hikari connections and 10 bulkhead slots. Under overload you get longer queues, not more throughput. The overload result in benchmarks.md (a pool of 10/10 with 200 waiting) would look the same, with more waiters.
- **Pinning (JDK 21):** a virtual thread blocked inside `synchronized` pins its carrier thread. The JDBC driver and some libraries synchronise internally. JDK 24 removed most of the pinning cases; this project is on 21.
- **ThreadLocal caches:** each virtual thread is new, so per-thread caches stop caching.
- **To measure it:** run create-booking at 40/s and 60/s with `POLL=0`, with and without the property, on a quiet machine. Compare accept p95, saga p95, sagas finished per second, and Hikari pending.

## p95 rather than the average; coordinated omission
- **Report percentiles from histograms, never averages.** At 80/s with 16 kick-off threads, the average accept time was 2.1 s, but the p95 was 7.3 s and the p99 9.8 s: one request in twenty waited more than three times the average. The services publish histograms (`percentiles-histogram`, S24), so percentiles can be aggregated across instances; summaries cannot.
- **Coordinated omission.** A closed-model generator (N users, each sending the next request when the last returns) slows down when the server does, and so it never measures the requests that would have arrived during a stall. Every non-smoke scenario here uses arrival-rate executors, an open model: iterations start on schedule whatever the server does. A stall then shows up as latency and as `dropped_iterations` when the VU pool runs out, and both are reported.
- **The load generator can be the bottleneck.** The polling version of create-booking is partly closed-loop, because a VU waits for its saga. Once sagas slowed down, pollers multiplied and became much of booking's load (k6 made 780 req/s, mostly polls, while offering 80 bookings/s). Capacity runs therefore use `POLL=0` and measure saga time on the server.

## Design choices and trade-offs
- **Server-side saga timing from the database, not from client polling.** It is exact and adds no load. The cost is that it measures to the saga's last write, not to when a client sees the result. k6's polled `saga_completion` is still reported at low rates as the client-side view.
- **The spend producer is the simulator, not k6.** k6 needs a custom build (xk6-kafka) to speak Kafka, and the simulator already produces valid, seeded events. Throughput is measured where it matters, at the consumer, using `processed_at`.
- **Load tests run with raised rate limits (profile `loadtest`).** All load comes from one IP and a few users, so the real limits would measure only 429s. The limiter still runs: each request still pays its Redis round trip.
- **A switch for the cache, rather than evicting or shortening the TTL.** A TTL of 0 would still pay the Redis round trips and the single-flight cost. The switch removes the cache entirely, which is the "without" the experiment needs. It defaults to on, and its unit test proves it never touches Redis.
- **Single 60 s runs, repeated where results looked odd.** On a shared laptop, more repetitions would mainly measure the laptop. The headline comparison (cache on vs off) was repeated, and the outlier run is shown, not dropped.
- **No fixes in this session.** The serial recovery runner and the pool sizing are clear candidates, but changing them is a design decision that needs its own before/after measurement. S26's job was to measure honestly. Both are in the Known issues in STATE.md.

## Known limitations
- Everything shares one 8 GiB machine that was swapping. The 5-minute soak at 20/s is inconclusive (benchmarks.md).
- Virtual threads and alternative pool sizes were not measured.
- One instance per service. Multi-instance behaviour (lease contention, cache sharing) was not measured.
