# Resume bullets, honesty statement and pitches

## Rules for every line
- **Measured only.** Each number below comes from `docs/benchmarks.md`, `docs/e2e-report.md` or a Maven run. Each was measured on one Apple M1 with 8 GiB of RAM, with the services, Postgres, Kafka, Redis and k6 all sharing the laptop, on 2026-12-13. Say "on a single laptop" whenever a throughput or latency number comes up.
- **Simulated means simulated.** There are no real card networks, no PCI-DSS, no KYC, no airline or GDS, and no real payment gateway.
- **Effect, not delivery.** Say exactly-once *effect* through idempotent consumers. Never say exactly-once delivery.
- Be ready to explain any line down to the code, and to name the file.

## What is simulated (say this up front)
> "It's a simulated travel-card platform. Card spend comes from a deterministic simulator, payments go to a gateway simulator I can inject faults into, and flights are seeded. The external systems are fake on purpose. What's real is the engineering they force: retries, duplicates, out-of-order events, partial failures and concurrent spending, all on real Postgres, Kafka and Redis."

## Bullets (pick 4-5)
- **Saga.** Built a Java 21 / Spring Boot travel-rewards and flight-booking backend (3 services, Postgres per service, Kafka, Redis). An orchestrated, DB-driven saga (hold → coins → authorize → ticket → commit → capture) recovers from a crash at any step. **19 end-to-end fault scenarios** (killed services, lost responses, flaky gateway, outages) all pass a 6-invariant check across the 3 databases.
- **Correctness under concurrency.** Proven with real-thread Testcontainers tests: **200 parallel coin reservations against a balance for 50 gave exactly 50 successes**, **500 concurrent holds on 30 seats gave exactly 30**, and an expiry-vs-confirm race repeated **1,000 times** always resolved to exactly one outcome. Each test was shown to fail with its safeguard removed.
- **Reliable messaging.** Transactional outbox, idempotent Kafka consumers with retry tiers, a DLQ and a replay tool, and an append-only double-entry ledger guarded by DB triggers. After **about 24,000 load-test bookings, all 24,190 confirmed bookings matched captured payments and committed coin reservations one-to-one**, with no orphaned holds.
- **Load testing.** k6 with open-model load on a single laptop. Search p95 was **2.5-3 ms up to 2,000 requests/s**. A Redis cache cut database commits **78× (59,792 → 765) at 1,000 requests/s**. The booking saga's p95 was **178 ms at 40 bookings/s**. I traced saturation at 80/s to the 10-connection pool and client polling, not the CPU.
- **Security.** RS256 JWTs with refresh-token rotation and reuse detection, and a Redis token-bucket rate limiter (login fails closed). An Nginx edge check found and fixed an `X-Forwarded-For` spoof that bypassed the limiter. ArchUnit rules enforce the injected clock and module boundaries; I found that the ArchUnit JUnit engine was silently running 0 rules, and fixed it.
- *(Throughput, if asked:)* The rewards pipeline processed **10,000 card events in 30.53 s (about 328 events/s)** on one laptop, with dedupe and ledger posting per event.

Things to **not** claim: production traffic, real users, PCI, a mobile app (Flutter was planned and not built), distributed tracing (a stretch goal, not built), CI green on GitHub (the workflows exist but have not run there), or tuned resilience settings (they are documented defaults).

## 60-second pitch
"I built a simulated travel credit-card platform. You spend on a card, earn reward coins, and book flights paying partly in coins and partly by card. The interesting part is correctness when things fail. A booking touches three databases, for seats, coins and money, so I used an orchestrated saga stored in Postgres. Each step is idempotent, and each step before ticketing has a compensation. Coins live in an append-only double-entry ledger, and card events come through Kafka with an outbox and idempotent consumers, so duplicates never double-credit. I proved it with concurrency tests on real Postgres, and with an end-to-end suite that kills services mid-step and then checks six invariants across all three databases. Then I load-tested it on my laptop and found the real bottleneck was the connection pool and client polling, not the CPU."

## 3-minute pitch (structure)
1. **Problem (20 s).** Card spend → coins → booking with coins plus cash. Three sources of truth: seats, coins and money.
2. **The invariants (30 s).**
   1. Never oversell.
   2. The ledger balances and is append-only.
   3. The wallet equals its lots and ledger, and is never negative.
   4. One effect per request or event.
   5. Every saga ends clean.
   6. Money is integers.
3. **Architecture (40 s).**
   - The rewards consumer: Kafka keyed by card, dedupe in the same transaction, retry tiers and a DLQ, and an outbox for events.
   - Booking: a 202 plus a saga in `saga_instances`, claimed with a version and lease. The pivot is ticketing.
   - TCC tries: coin reservation, card authorization, seat hold.
4. **The hard case (30 s).** The payment response is lost after the gateway succeeded. Retry with the same idempotency key; if retries are exhausted, void by reference, with a tombstone. Show E02.
5. **Proof (30 s).** Concurrency tests with real threads and a break-it check; 19 e2e fault scenarios; the cross-DB reconciliation after about 24k bookings.
6. **What I learned from measuring (20 s).** The pool and polling saturated first. The cache protects the database more than it cuts latency.
7. **What I'd do next (10 s).** Push instead of polling, tracing, settlement-file reconciliation, replication factor 3 Kafka, and sharding rewards by user.
