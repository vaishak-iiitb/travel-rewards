# S15: Search and caching (booking-service)

API: `docs/api/booking-search.md`. Decisions: ADR-17 (inventory counters), ADR-26 (search and cache).

## What was built
- **V002.** The booking schema from blueprint 5.6, with a few additions:
  - `UNIQUE(flight_no)` on schedules;
  - `CHECK`s on `arrival_at > departure_at` and `expires_at <= hard_expires_at`;
  - `coins_used` and `cash_paise` must be at least 0;
  - indexes for booking history, saga steps, passengers, and the live holds per bucket.
  
  The holds, bookings, tickets and saga tables exist now and are used from S16 on.
- **V003.** 14 simulated schedules (TR101 to TR601) on domestic Indian routes, with days-of-week bitmasks (daily, Mon-Fri, Sat+Sun).
- **`FlightSeeder`.** Expands the schedules into `flight_instances` and five fare buckets each, for `[today, today+90)`. It runs on startup and daily at 00:15 IST to roll the window forward.
  - Idempotent through the natural keys with `ON CONFLICT DO NOTHING`. A rerun never resets the seats of a bucket that already has holds against it, which the test checks.
  - All seeded airports are IST, so `dep_time` is interpreted in `Asia/Kolkata`.
- **`FlightSearchService`.** Cache-aside over `FlightSearchRepository`, plus `SingleFlight`, `SearchCache` (Redis, fails open) and `GET /api/flights/search`.

## The query and its index
```sql
... FROM flight_instances fi JOIN fare_buckets fb ON fb.flight_instance_id = fi.id AND fb.cabin = :cabin
WHERE fi.origin = :o AND fi.destination = :d AND fi.departure_at >= :dayStart AND fi.departure_at < :nextDayStart
ORDER BY fi.departure_at, fb.price_paise
```
- **Composite index column order.** `idx_flights_search (origin, destination, departure_at)` puts the equality columns first and the range column last. Postgres descends to `(DEL, BOM, dayStart)` and reads forward until `nextDayStart`, and the rows come out already ordered by `departure_at`.
  - With `departure_at` first, the range would come first and the route columns would filter inside it: every route's flights for that day would be read.
- **The join** uses `fare_buckets`' `UNIQUE(flight_instance_id, cabin, fare_class)` index. No extra index is needed: the unique constraint already serves `flight_instance_id = ? AND cabin = ?`.
- **Not covering.** The index holds the key columns only, so each flight costs a heap fetch. It is a few rows per route per day, so `INCLUDE (flight_no, arrival_at, status)` would save little and grow the index.
- **Plan on the local Compose database** (one run, 2026-12-13, 1,055 instances / 5,275 buckets seeded):
  ```
  Incremental Sort  (Presorted Key: fi.departure_at)
    ->  Nested Loop
          ->  Index Scan using idx_flights_search on flight_instances fi
                Index Cond: ((origin = 'DEL') AND (destination = 'BOM') AND (departure_at >= …) AND (departure_at < …))
          ->  Index Scan using fare_buckets_flight_instance_id_cabin_fare_class_key on fare_buckets fb
  Execution Time: 0.193 ms
  ```
  The timing is a single `EXPLAIN ANALYZE` on a warm, tiny dataset: it shows the plan shape, not a benchmark (see S26).
- **The automated check.** `FlightSeederTest.searchUsesTheCompositeIndex` seeds 90 days, runs `ANALYZE`, then asserts that the `EXPLAIN` output names `idx_flights_search` and contains no `Seq Scan on flight_instances`.

## Cache-aside, and why not write-through
- **On a read:** get the key. On a miss, load from Postgres (single-flight), put it with a jittered TTL, and return it.
- **Write-through** (update the cache on every hold) would keep seat counts fresher, but every hold would then write Redis in the hot path. A failed Redis write would also have to be reconciled with a committed DB transaction. Search doesn't need fresh counts, because the hold is the authority.
- **Invalidation is TTL-only.** Event invalidation (evict on each hold) is precise, but seat counts change constantly, so it would churn the cache. Schedule changes are rare and can wait one TTL.
- **The stance: "search is eventually consistent, booking is strongly consistent."** A search can show 18 seats while 5 remain. The hold's `UPDATE ... WHERE seats_available >= n` decides. `theSecondSearchIsACacheHitAndMayBeStaleUntilTheTtl` pins this behaviour down.
- **What the key leaves out.** It is route, date and cabin only. Passenger count, "not departed yet", sort and page are applied after the cache, so a party of 4 and a party of 1 share one entry (`oneCachedEntryServesEveryPassengerCount`). Departed flights are filtered with the injected clock at read time, so a cached entry never offers a flight that has left.

## Cache pitfalls handled
- **Stampede (dog-pile).** When a hot key expires, many concurrent requests miss together and all hit the database.
  - Per-key `SingleFlight`: the first caller loads and the rest wait on its future. `SingleFlightTest` has 50 threads behind a barrier and expects 1 load; with the guard bypassed it sees 50 loads.
  - The guard is per JVM: N instances cause at most N loads per key, which is fine here. A cluster-wide guard would need a Redis lock (`SET NX PX`) or probabilistic early refresh.
- **Synchronized expiry.** Entries written together (say, after a cache flush) would all expire in the same instant. TTL = 45 s plus or minus a uniform 15 s spreads them across 30-60 s (`TtlJitterTest`).
- **Redis outage.** `SearchCache` turns every Redis error into a miss or a skipped put, counted as `booking.search.cache{result=error}`. Search keeps working from Postgres, and Redis health is excluded from `/actuator/health`. `SearchCacheFailOpenTest` points a real Lettuce client at a closed port.
- **Cache poisoning by format change.** The key carries a version (`search:v1:`). Changing the cached JSON shape means bumping the version, not reading old entries into a new type.

## Tests
- `FlightSeederTest` (4, Postgres):
  - exact instance and bucket counts for two weeks, including the weekday and weekend schedules;
  - the IST departure instant and the price rule;
  - a rerun creates nothing and preserves held seats;
  - a longer window adds only the new days;
  - the EXPLAIN index check.
- `FlightSearchIntegrationTest` (8, HTTP + Postgres + Redis):
  - order, fares and totals; weekday and weekend schedules;
  - cabin and passenger filters; departed flights hidden;
  - sorting and paging; hit, miss and staleness; one entry for all passenger counts; the 422 matrix.
- `SingleFlightTest` (3), `SearchCacheFailOpenTest` (1), `TtlJitterTest` (3).

## Design choices and trade-offs
- **Pages, not cursors**, unlike the rewards statement. A route-day has a handful of flights, all in one cached list, so offsets cost nothing and cannot shift between pages unless the cache entry is replaced. The rewards statement grows without bound; this list does not.
- **Prices derived from duration** (Rs 35 a minute, times a class multiplier) keep the seed small and deterministic. Real fares come from fare filing (ATPCO) and revenue management.
- **IST only.** One zone keeps the seeder trivial. Multi-zone schedules would need the origin airport's zone in `flight_schedules`, and the `date` parameter defined as origin-local.
- **Seeding inside the service** (startup plus daily cron) rather than as a migration. Flyway data migrations would bake fixed dates into history; the window has to move with the clock.
- **Search is public.** It reveals nothing user-specific. Booking endpoints (S18) will require the user JWT, validated locally with the rewards public key (ADR-21).
