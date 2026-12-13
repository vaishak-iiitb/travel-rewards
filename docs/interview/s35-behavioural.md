# S35: Behavioural stories (STAR)

Each story below happened while this project was being built, and each is recorded in the git history, `docs/HANDOFF_AUDIT.md` or a session note. Tell them in your own words, and only claim what you can explain line by line. If an interviewer asks how the project was built, describe the tooling honestly; these stories hold up either way because they are about engineering judgement.

## 1. Hardest bug: the architecture tests that tested nothing (learning something new)

- **Situation.** S25 added ArchUnit rules. Examples: no `Instant.now()` (time must come from an injected `Clock`), no field injection, and no package cycles.
- **Task.** Make the rules actually guard the codebase.
- **Action.**
  - Before trusting them, I planted a violation (an `Instant.now()` call). The build stayed green.
  - Digging in showed the ArchUnit JUnit 5 engine reported **0 tests** under Spring Boot 3.5's JUnit platform, on both 1.3.0 and 1.4.1.
  - I switched to ArchUnit core called from plain Jupiter `@Test` methods (`rule.check(classes)`).
  - The planted violation then failed the build. I removed it.
- **Result.** There are 26 working architecture tests across 4 modules, and ADR-25 records the deviation. That same rule run also found a real package cycle (cache ↔ flights), which I fixed in a separate refactor commit.
- **Lesson.** A test you have never seen fail is not yet a test. The break-it check is now part of every session.

## 2. Trade-off decision: caching search, measured rather than assumed

- **Situation.** Search had a Redis cache-aside with a 45 s ± 15 s TTL. The cache costs staleness and adds a dependency.
- **Task.** Decide whether it earned its place.
- **Action.**
  - I added a switch (`booking.search.cache-enabled`) and ran the same k6 load, 1,000 requests/s, with it on and off.
  - I measured the DB side, not just latency.
- **Result.** With the cache on there were 765 booking_db commits; with it off, 59,792. Postgres CPU averaged 1% vs 14%. The p95 was 2.89 ms vs 4.12 ms, which is barely different. That told me the cache is about *protecting the database*, not about latency at this load.
- **Keeping the staleness safe.** I kept the cache, documented the staleness, and made sure availability in search stays advisory: only the hold's conditional decrement sells a seat.

## 3. Testing for correctness: the X-Forwarded-For spoof

- **Situation.** The rate limiter's tests passed, and an Nginx edge sat in front of the services.
- **Task.** Verify the live setup rather than trust the unit tests.
- **Action.**
  - I sent requests through the real edge, including a forged `X-Forwarded-For` header.
  - The limiter keyed on that client-supplied IP, so every forged IP got a fresh bucket. The limit could be bypassed entirely.
  - The same check showed duplicate security headers from both Nginx and Spring.
- **Result.**
  - Nginx now *overwrites* `X-Forwarded-For` with `$remote_addr`, and it hides the upstream security headers.
  - I re-ran the live checks to confirm, and documented the edge in ADR-22, ADR-25 and the security note.
- **Lesson.** Unit tests verify the code; only a live check verifies the deployment's trust boundaries.

## 4. Ambiguity: "the booking path is slow under load: add threads?"

- **Situation.** At 60 bookings/s offered, only about 19 sagas/s completed, and at 80/s it saturated. The obvious fix was more saga threads.
- **Task.** Find the actual bottleneck before changing anything.
- **Action.**
  - I raised the saga kick-off pool from 4 to 16 threads and measured: 18.9 vs 21.8 sagas/s, barely better.
  - I measured server-side saga latency from the database rather than from the client.
  - I watched Hikari: 10 of 10 connections in use, about 200 threads waiting.
  - Little's Law (L = λW) explained it. The pool and the bulkheads of 10 were the limit, and client polling added load exactly when the system was overloaded.
- **Result.** The benchmarks page says this plainly, including that the 5-minute soak was inconclusive. The fix list is ordered by evidence: pool sizing, push instead of polling, then more instances.
- **Lesson.** Measure the queue, not the symptom.

## 5. Cutting scope

- **Situation.** The plan had 35 sessions, including a Flutter client (S28-S31), a menu of S27 stretch items (cancellation saga, velocity rules, CDC, async saga transport) and OpenTelemetry tracing (an ADR-24 stretch).
- **Task.** Finish a defensible project with the time and tools available.
- **Action.**
  - Flutter wasn't installed, so I cut S28-S31 and recorded that in the audit, ADR-27 and the README instead of shipping a half-client.
  - I built one S27 item (velocity rules, which reused the S25 rate-limit plumbing and touched no invariant) and left the others, which would each have reopened the saga. I kept the plan's MVP line (S1-S23, S26, S32, S35) intact: ledger, wallet concurrency, idempotent consumer, outbox, holds, saga and failure suite, and load numbers.
- **Result.** Every claimed feature is tested, and every missing one is listed as a limitation.

## 6. A process bug: the quick start that only worked on my machine

- **Situation.** The documentation said to run a service with `cd module && mvn spring-boot:run`.
- **Task.** Before finishing the docs (S32), verify the quick start from a **fresh clone**.
- **Action.**
  - In a scratch clone it failed: the sibling SNAPSHOT modules weren't in `~/.m2`. My working copy had hidden that.
  - I added `make run` and `make stop` (built jars started by a script, logs in `.run/`) in a separate `fix(dev)` commit, and updated the docs and CI artifact paths.
- **Result.** The quick start works from a clean checkout. The demo booking was verified end to end (CONFIRMED with a PNR).

## 7. A mistake I made (and owned)

- **Situation.** That fresh-clone check ran in a scratch copy of the repo.
- **Action that went wrong.** To clean up, I ran `docker compose down -v` in the copy. `docker-compose.yml` pins the project name (`name: travel-rewards`), so the copy shared the *same* containers and volume as the main checkout. The command deleted the shared Postgres volume.
- **Impact.** Only locally generated data was lost: about 24k load-test bookings and demo rows. No code, and the measurements were already recorded.
- **What I did.**
  - I stated it plainly in the audit and the session note.
  - I re-initialised and re-verified on the empty database.
  - I recorded the hazard so it can't recur silently: clones share containers, so never run `down -v` from a copy.
- **Lesson.** Read what a destructive command will touch before running it, and check the scope (the project name), not just the directory.
