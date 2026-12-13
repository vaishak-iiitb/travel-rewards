# Benchmarks

Every number on this page was measured on the machine below, on the date given, with the commands shown. Nothing here was estimated or copied from elsewhere. Everything is simulated: the flights, the card payments (payment simulator) and the coins.

## Machine and setup (2026-12-13)

| | |
|---|---|
| Machine | Apple M1, 8 cores, 8 GiB RAM, macOS 26.6.2 |
| Docker | 29.7.2; VM with 8 CPUs and 3.8 GiB memory. Postgres 16-alpine, Redis 7-alpine, Kafka (apache/kafka 3.9.0) and Kafka UI from `docker-compose.yml` |
| JVM | OpenJDK 21.0.12.1; each service `java -Xmx512m -jar` (`scripts/services.sh`) |
| Load generator | k6 v2.3.0, on **the same machine** as the services and the databases |
| Service settings | Spring profile `loadtest` (rate limits raised, see below). All other settings are defaults: Hikari pool 10 per service, Tomcat 200 threads, platform threads (virtual threads off), saga kick-off pool 4 threads with a 256-slot queue, payment simulator with no added latency |
| Data | 14 flight schedules seeded 90 days ahead, 5 fare buckets per flight; booking tables grew from about 0 to 24k bookings over the session |

**Read every number with these caveats:**
- **The services, Postgres, Kafka, Redis and k6 share one 8 GiB laptop.** They compete for CPU and memory. Absolute numbers would differ on separate machines; the comparisons between runs on this page are what is meant to transfer.
- **The machine was memory-constrained.** At the end of the session, swap use was 7.2 of 8 GB, and pages were still being swapped out during the last measurements. Swap was not checked before the earlier runs, so no run here is claimed to be swap-free. Runs that were repeated agreed with each other (see below).
- **Another workload started during the soak run**: a container not belonging to this project. The soak result is therefore recorded as inconclusive.
- **Each result is a single 60 s run** unless marked as repeated. There are no confidence intervals.

The rate limits were raised because all load comes from 127.0.0.1 and a few users. With the real limits the benchmark would only measure 429s. The limiter still runs on every request, so each request still pays one Redis round trip.

## How to reproduce
```bash
make up && make keys && make build
scripts/services.sh start                      # the 3 jars, profile loadtest; logs in .run/
USERS=100 TXNS_PER_USER=30 scripts/loadtest-prepare.sh   # test users with coins -> load-tests/.data/users.json
# warm-up before each measured run (JIT):
k6 run -q -e SCENARIO=constant -e RATE=50 -e DURATION=20s load-tests/search.js
# measured runs:
k6 run -e SCENARIO=constant -e RATE=1000 -e DURATION=60s -e MAX_VUS=500 load-tests/search.js
k6 run -e SCENARIO=constant -e RATE=40 -e DURATION=60s load-tests/create-booking.js
k6 run -e SCENARIO=constant -e RATE=60 -e DURATION=40s -e POLL=0 load-tests/create-booking.js
scripts/saga-latency.sh <ISO start time>       # server-side saga duration from booking_db
COUNT=5000 scripts/bench-spend.sh              # spend events: simulator -> Kafka -> rewards consumer
# search without the cache:
scripts/services.sh stop && BOOKING_ARGS=--booking.search.cache-enabled=false scripts/services.sh start
scripts/services.sh stop
```
Scenarios (`SCENARIO=`) are listed in `load-tests/README.md`. All of them except smoke use arrival-rate executors, an open model, so a slow server shows up as latency and dropped iterations instead of a lower offered load.

## 1. Flight search (`GET /api/flights/search`)
Random route among the 11 seeded routes and a random date 1-30 days ahead: 330 distinct cache keys. Constant arrival rate, 60 s per run.

| Offered rate | Cache | Achieved req/s | p50 | p95 | p99 | max | Errors | Dropped iterations |
|---|---|---|---|---|---|---|---|---|
| 200/s | on | 200 | 2.20 ms | 4.11 ms | 7.54 ms | 26 ms | 0 | 0 |
| 500/s | on | 500 | 1.57 ms | 3.10 ms | 7.33 ms | 32 ms | 0 | 0 |
| 1000/s | on | 1000 | 0.94 ms | 2.55 ms | 7.36 ms | 53 ms | 0 | 22 |
| 1000/s (repeat) | on | 1000 | 0.96 ms | 2.89 ms | 9.23 ms | 50 ms | 0 | 28 |
| 2000/s | on | 1998 | 0.86 ms | 3.00 ms | 9.35 ms | 43 ms | 0 | 95 |
| 200/s | off | 200 | 2.62 ms | 4.86 ms | 11.25 ms | 69 ms | 0 | 0 |
| 500/s | off | 498 | 1.79 ms | 4.95 ms | 15.27 ms | 305 ms | 0 | 82 |
| 1000/s | off | 981 | 1.33 ms | 13.13 ms | 206.56 ms | 1858 ms | 0 | 1161 |
| 1000/s (repeat) | off | 1000 | 1.31 ms | 3.06 ms | 8.84 ms | 33 ms | 0 | 14 |
| 1000/s (repeat 2) | off | 1000 | 1.34 ms | 4.12 ms | 12.86 ms | 42 ms | 0 | 22 |
| 2000/s | off | 1998 | 1.41 ms | 5.53 ms | 21.25 ms | 145 ms | 0 | 129 |

Ramp (0 to 1000/s over 1 min, 2 min hold, 20 s down), cache on: 160,015 requests, p95 2.47 ms, p99 5.78 ms, 0 errors.
Spike (250/s, then 2000/s for 30 s, then back), cache on: 86,158 requests, p95 2.99 ms, p99 7.45 ms, 0 errors.

**The before/after experiment: Redis cache on vs off, at 1000 req/s for 60 s:**

| | booking_db transactions committed during the run | Postgres container CPU (avg / max of 20 samples, 100% = one core) | p95 |
|---|---|---|---|
| Cache on | 765 | 1% / 9% | 2.89 ms |
| Cache off | 59,792 | 14% / 23% | 4.12 ms |

**What this shows:** with 330 hot keys and a dataset that fits in Postgres's buffers, the database answers an indexed search in about a millisecond. The cache therefore barely changes client latency at these rates. What it removes is database work: 78 times fewer transactions and about a thirteenth of the CPU. That headroom matters because the same Postgres instance also serves the booking write path (section 2). The first cache-off run at 1000/s had a p99 of 207 ms and a 1.9 s maximum; two repeats did not reproduce it, so it is treated as a one-off stall.

**Not measured:** a larger key space (cold misses), Postgres under concurrent write load while searching, and a cache stampede at a key's expiry.

## 2. Create booking (`POST /api/bookings` plus the saga)
One passenger; 1 coin plus the rest paid by a simulated card token; a random economy fare bucket (the search's default cabin) among about 1,050 buckets on 11 routes, days 2-31. Two measures are taken:
- the **accept latency** (the 202) on the client;
- the **saga duration** on the server: the terminal `saga_instances.updated_at` minus `bookings.created_at`, from `scripts/saga-latency.sh`.

k6's own `saga_completion` (POST to the terminal status seen by polling) is also shown. It is quantised by the 200 ms poll interval, so it can be no lower than about 210 ms.

**Below saturation** (polling on, 100 users, 60 s, default settings):

| Offered rate | Bookings confirmed | Accept p50 / p95 / p99 | Saga duration (server) p50 / p95 / p99 / max | k6 saga_completion p95 |
|---|---|---|---|---|
| 10/s | 583 | 15.2 / 25.1 / 38.9 ms | 50 / 86 / 132 / 170 ms | 232 ms |
| 20/s | 1,201 | 10.1 / 26.5 / 52.8 ms | 41 / 94 / 191 / 327 ms | 234 ms |
| 40/s | 2,400 | 9.6 / 31.0 / 54.2 ms | 45 / 178 / 250 / 297 ms | 248 ms |

All bookings were confirmed, with 0 errors, 0 unfinished and 0 dropped iterations. The NFR targets (blueprint 2.2) are met at these rates: accept p95 < 300 ms and saga p95 < 3 s. The 10/s run used an earlier set of 20 users.

**Above saturation:**

| Run | Accept p50 / p95 | Saga duration (server) p50 / p95 | Sagas finished per second | Notes |
|---|---|---|---|---|
| 80/s, polling, kick-off 4 | 34 / 141 ms | 11.5 s / 13.6 s | not derived (1,870 confirmed while k6 ran) | k6 dropped 2,930 iterations: VUs were tied up polling |
| 80/s, polling, kick-off 8 | 1.10 s / 5.59 s | 41.3 s / 73.1 s | | started with an unfinished backlog from the previous run: not a clean comparison |
| 80/s, polling, kick-off 16 (clean start) | 1.15 s / 7.25 s | | | 51 confirmed and 871 unfinished when k6 stopped (all completed later). Booking's Hikari pool at 10/10 active with 164 to 203 waiting from 40 s on (sampled every 5 s); rewards and payment pools near idle |
| 80/s, POLL=0, kick-off 4 | 3.87 s / 8.18 s | 114 s / 163 s | | 3,643 POSTs accepted, 1,158 iterations dropped |
| 60/s for 40 s, POLL=0, kick-off 4 | 34 / 164 ms | 13.9 s / 84.3 s | 18.9 (2,397 bookings, last one finished 127 s after the first was accepted) | Hikari: 15 connection borrows per booking, 4.9 ms average hold |
| 60/s for 40 s, POLL=0, kick-off 16 | 134 / 484 ms | 9.9 s / 68.2 s | 21.8 | 60 FAILED: 57 test users out of coins, 3 sold out |

**What this shows:**
- **The saga path saturates between 40 and 60 bookings/s on this machine.** The accept path stays fast for longer, because a 202 only needs one transaction.
- **Past saturation, throughput falls instead of levelling off:** 40/s were completing at 40/s, while 60/s offered completed at only 19 to 22/s. Sagas that do not fit in the kick-off pool's queue wait for the 1 s recovery runner. The runner works through due sagas one at a time, roughly 7 steps of HTTP calls and transactions each. The backlog then drains at the runner's pace.
- **More kick-off threads did not help.** A booking costs about 15 connection borrows (about 2 per saga step) from booking's pool of 10, which it shares with the HTTP threads, and each downstream client has a bulkhead of 10 concurrent calls.
- **Polling in the load generator amplifies overload.** Each in-flight saga keeps a VU and booking-DB connections busy with GET polls, so once sagas slow down the pollers multiply. Hence `POLL=0` for capacity runs.
- **Nothing broke under overload.** After about 24k bookings, many of them past saturation, the cross-database check found:
  - 24,190 CONFIRMED bookings matched one-to-one by 24,190 CAPTURED payments, and by committed coin reservations for every coin booking;
  - 0 orphan holds on the 82 FAILED bookings (business answers, plus 3 that gave up after 5 pre-pivot attempts: 2 with the rewards circuit breaker open, 1 on a closed connection, all compensated);
  - all 5,275 fare buckets with `seats_total - seats_available` equal to their active and confirmed holds; 0 negative.

  The remaining non-matches were the two `demo-booking-*` reservations from `scripts/demo-rewards.sh` and one authorization from the S14 manual payment demo. Neither involves a booking.

**Parallel recovery runner (measured 2026-12-13, after S35).** `booking.saga.runner-threads` drives one run's due sagas on N workers instead of one at a time. The claim (version plus lease) still lets only one worker per saga through. Same machine and setup as above, with fresh test users. Each row is 60/s offered for 40 s with `POLL=0` and kick-off 4, run back to back, waiting until every saga had ended. Sagas per second is bookings divided by (last saga end minus first booking accepted). The machine was swapping (4.6-5.1 GB of swap in use).

| Runner | Bookings | Sagas finished per second | Saga duration (server) p50 / p95 | Accept p95 (k6) |
|---|---|---|---|---|
| 1 thread (the old serial loop) | 2,400 confirmed | 21.7 | 13.6 s / 69.9 s | 617 ms |
| 4 threads (new default) | 2,397 confirmed | 29.9 | 23.5 s / 40.6 s | 1.05 s |
| 8 threads | 2,385 confirmed | 32.9 | 15.2 s / 31.4 s | 1.33 s |
| 1 thread, repeat | 2,400 confirmed | 23.7 | 11.5 s / 60.3 s | 295 ms |

An earlier session the same day measured 4 threads at 31.9 and 31.6 sagas/s. A serial run in that session gave 7.4/s on a heavily swapping machine; it is not shown because the clean repeat above did not reproduce it.

**What this shows:** parallel recovery raises overflow throughput by about 30-50% and roughly halves the saga p95. Going from 4 to 8 threads adds little, because the booking Hikari pool of 10 is the next limit. The cost is visible in the accept p95: the runner's workers now compete with the HTTP threads for the same 10 connections. The default is therefore 4, not 8, and the pool size is the next thing to measure.

**What would raise the ceiling further (not done; each needs its own measurement):**
- a larger booking Hikari pool, sized with the formula in docs/notes/performance.md;
- fewer transactions per step, by merging claim and record where the step allows it;
- running the generator on another machine.

**The 5-minute soak at 20/s is inconclusive.** Accept p95 was 1.8 s and 2,686 sagas were unfinished at the end; all of them later completed, 0 lost. During the run the machine was swapping heavily and a foreign container started. The same rate had passed cleanly in a 60 s run. It needs a re-run on a quiet machine before it says anything about the code. Checked and ruled out: the saga runner's due query (it uses `idx_saga_due`, 0.66 ms at 24k sagas).

## 3. Card spend events (Kafka to rewards)
k6 has no Kafka client without the xk6-kafka extension, so `scripts/bench-spend.sh` uses the spend-simulator as the producer. It publishes 5,000 transactions with 0% duplicates, refunds and reorders, which is 10,000 events (about 2 per transaction) across 100 users. It then measures consumption from `rewards_db.processed_messages`.

| Run | Events | Publish (simulator wall time, including JVM start) | Consumed in (first to last `processed_at`) | Consumer throughput |
|---|---|---|---|---|
| 2026-12-13 | 10,000 | 1.59 s | 30.53 s | **327.6 events/s** |

One rewards instance; the main listener runs 3 consumer threads (`rewards.consumer.main-concurrency`, default 3) over 6 partitions. Each event is one database transaction: dedupe insert, state transition, earn or clawback, then the outbox. The blueprint's aim of "hundreds of spend events/sec" is met on this machine. There is a single run, measured while the machine was swapping.

## Not measured
- **Virtual threads (`spring.threads.virtual.enabled=true`) and Hikari pool sizes other than 10** (the 16-thread kick-off run aside). The method for both is in docs/notes/performance.md.
- **Multiple instances of a service.**
- **Latency to and from real networks.** Everything here is loopback or Docker Desktop's virtual network.

## CI
The `load-smoke` job in `.github/workflows/ci.yml` runs both k6 scripts in smoke mode against the real jars. That is a few iterations, with behaviour checks only and no latency thresholds. CI runners are shared machines, so no numbers are recorded from them. The job has not run on GitHub yet: the branch has not been pushed. The same steps were run locally.
