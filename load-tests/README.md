# Load tests (k6)

Measured results, machine specs and caveats: [docs/benchmarks.md](../docs/benchmarks.md). Method and reasoning: [docs/notes/performance.md](../docs/notes/performance.md).

| Script | One iteration |
|---|---|
| `search.js` | `GET /api/flights/search`, random seeded route, date 1..`DAYS` (30) ahead |
| `create-booking.js` | `POST /api/bookings` (1 passenger, `COINS` coins + simulated card), then polls `GET /api/bookings/{id}` every `POLL_MS` until it is final (`POLL=0`: POST only) |

Spend events are produced by the spend-simulator (`scripts/bench-spend.sh`): k6 has no Kafka client without xk6-kafka.

`SCENARIO` (default `smoke`):
| Value | Shape |
|---|---|
| `smoke` | 1 VU, `ITERATIONS` (5) iterations; behaviour thresholds only (CI) |
| `constant` | `RATE`/s for `DURATION` (1m) |
| `ramp` | 0 -> `RATE`/s over 1 min, hold 2 min, down over 20 s |
| `spike` | `RATE`/4, jump to 2 x `RATE` for 30 s, back |
| `soak` | `RATE`/s for `SOAK_DURATION` (10m) |

All but smoke are arrival-rate (open model) executors; `PRE_VUS` / `MAX_VUS` size the VU pool. Thresholds: search p95 < 250 ms (own target); create-booking accept p95 < 300 ms and saga p95 < 3 s (blueprint NFR 2.2), 0 unfinished sagas, < 1% errors.

```bash
make up && make keys && make build
scripts/services.sh start                       # profile loadtest: rate limits raised
USERS=100 TXNS_PER_USER=30 scripts/loadtest-prepare.sh
k6 run -e SCENARIO=ramp -e RATE=500 load-tests/search.js
k6 run -e SCENARIO=constant -e RATE=20 load-tests/create-booking.js
scripts/services.sh stop
```
`load-tests/.data/` (test users, service logs, raw results) is gitignored.
