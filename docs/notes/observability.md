# S24: observability (metrics, logs, dashboards, alerts)

## What exists now

**Metrics.** All three services expose `/actuator/prometheus`. It is unauthenticated, like health; see the trade-offs below. Every metric carries the label `application=<service>`. HTTP server timings are published as histograms.

| Signal | Metric | Kind |
|---|---|---|
| RED per endpoint | `http_server_requests_seconds_{count,sum,bucket}{application,method,uri,status}` | histogram |
| Saga steps | `booking_saga_step_total{step,direction,result}`, `booking_saga_step_duration_seconds_bucket{step,direction,result}` | counter, histogram |
| Saga outcomes | `booking_saga_finished_total{state}` | counter |
| Saga health | `booking_saga_stuck` (alert), `booking_saga_in_flight` | gauge |
| Outbox | `booking_outbox_unpublished`, `booking_outbox_lag_seconds`; `rewards_outbox_unpublished`, `rewards_outbox_lag_seconds` | gauge |
| Kafka consumer lag | `kafka_consumer_fetch_manager_records_lag_max` (Micrometer's Kafka binder, rewards) | gauge |
| Holds | `booking_holds_active`, `booking_holds_swept_total` | gauge, counter |
| Remote calls | `booking_client_call_total{client,op,result}`, `booking_client_breaker_transition_total{client,to}` | counter |
| Payments (simulated) | `payment_operations_total{type}`, counted after commit (a replay is not counted); `payment_chaos_injected_total{kind}` | counter |
| Rewards | `rewards_consumer_messages_total{outcome,topic}`, `rewards_reservations_swept_total`, `rewards_reconciliation_mismatches` (alert) | counter, gauge |
| Lock contention | `rewards_wallet_lock_wait_seconds_bucket`: time to take a wallet row lock | histogram |
| USE (resources) | `hikaricp_connections_{active,pending}`, `jvm_memory_used_bytes`, `jvm_threads_live_threads`, `process_cpu_usage` | gauge |

The state gauges for booking (stuck, in flight, outbox, holds) moved from `BookingJobs` to `BookingMetrics`. They are now registered on every instance, whether or not it runs the jobs.

**Logs.** Profile `json-logs` (`SPRING_PROFILES_ACTIVE=json-logs`) switches console output to one JSON object per line. This uses Spring Boot's built-in `logstash` structured format, so no encoder dependency is needed. MDC fields appear as top-level keys:
- `correlationId`: `CorrelationIdFilter`, from `X-Correlation-Id` or generated.
- `userId`: the new `UserIdMdcFilter` in commons, set right after Spring Security. It is the token's `sub`: a user's UUID, or a service name.
- `sagaId` and `bookingId`: `SagaOrchestrator.advance`, so everything a step logs, including client warnings, carries them.

Real line from the test (the break-it run, see below):

```json
{"@timestamp":"2026-12-13T03:32:43.894841+05:30","message":"booking accepted id=019ebe62-... fare=019ebe62-... passengers=1 coins=10 replayed=false",
 "logger_name":"com.travelrewards.booking.bookings.BookingController","level":"INFO","userId":"da57c45e-...","correlationId":"corr-obs-test-1"}
```

**No personal data in logs.** Log lines carry ids and amounts only. `CreateBookingRequest` and `PassengerInput` now override `toString()` to redact names, dates of birth and the card token, so a stray `log.info("{}", request)` cannot leak them. Tests:
- booking: a full create with distinctive names, a date of birth and a card token, and none of them appears anywhere in the captured output;
- rewards: register, then log in with the right and a wrong password, and neither the email nor either password is logged.

**Break-it:** adding the request record to the log line made the booking test fail (the JSON line above, before redaction, contained `Zorabelle`, `Quixandra`, `1987-03-21` and `tok_visa_secret_42`). That is why `toString()` is redacted now.

**Dashboards and alerts.** `make obs-up` starts Prometheus (:9090, 5 s scrape of the three services on the host) and Grafana (:3000, anonymous read-only). Both are provisioned from `ops/`:
- *Travel Rewards - Services (RED + USE)*, with a service picker: rate, 5xx ratio, p95 by endpoint, 4xx, DB pool active and pending, heap, threads, CPU.
- *Travel Rewards - Business & Saga*: stuck and in-flight sagas, reconciliation mismatches, seats on hold, outcomes per minute, step p95, step results, remote calls, payments, consumed card transactions, outbox lag, consumer lag, wallet lock p95, sweeps, breaker transitions, search cache.
- `ops/prometheus/alerts.yml`:
  - `SagaStuck` (page): > 0 for 5 min;
  - `ReconciliationMismatch` (page);
  - `OutboxLagHigh` (ticket): > 60 s for 5 min;
  - `HighErrorRate` (page): > 5 % 5xx for 5 min;
  - `ConsumerLagHigh` (ticket).

  The thresholds are starting points. There is no load data yet (S26).

Verified on 2026-12-13 against the real services after the demo:
- all three targets `up`;
- the five rules loaded;
- both dashboards provisioned;
- every panel query ran without error.

Two panels were empty as expected: no 5xx responses and no breaker transitions had happened.

**Tracing: not wired.** ADR-24 marks OpenTelemetry as a stretch. Nothing in the code depends on it, and it was not tested here. The recipe is to start each service with the OpenTelemetry Java agent (`-javaagent:opentelemetry-javaagent.jar -Dotel.service.name=booking-service -Dotel.exporter.otlp.endpoint=...`). The agent instruments Spring MVC, the JDK HTTP client, JDBC and the Kafka clients, and propagates W3C `traceparent` over HTTP and Kafka headers. Until then, `correlationId` and the ids in MDC are how one request is followed across logs.

## Concepts, briefly

- **RED** (Rate, Errors, Duration) describes a *service* from its callers' point of view. **USE** (Utilisation, Saturation, Errors) describes a *resource*. For example, the DB pool: `active` is utilisation and `pending` is saturation. Dashboards need both: RED tells you users are hurting, and USE tells you which resource is why.
- **Histograms vs summaries.** A summary computes quantiles inside one process, and those quantiles cannot be averaged or combined across instances. A histogram publishes bucket counts, and `histogram_quantile` computes p95 over any set of instances and any time window. The cost is more series per metric (about 70 buckets by default), so histograms are turned on deliberately: HTTP, saga steps and the wallet lock.
- **Cardinality.** Every distinct label combination is a separate time series. Labels here are bounded enums (step, direction, result, client, op, status, URI *template*). User ids, booking ids and raw URLs never become labels; they belong in logs.
- **SLI and SLO.** An SLI is a measured ratio, for example "booking requests answered without 5xx" or "bookings that reach a terminal state within 60 s". An SLO is the target, for example 99.5 % over 28 days; the remaining 0.5 % is the error budget. This project has the SLIs (`http_server_requests`, `booking_saga_finished_total`, step histograms). Targets wait for real load data (S26), because an SLO picked without data is a guess.
- **Alert on symptoms and on broken invariants, not on causes.** Paging alerts here are "users get errors", "bookings are stuck" and "money does not reconcile". Causes such as breaker transitions or a high wallet lock wait are on the dashboards for diagnosis.

## Design choices and trade-offs

- **Spring Boot's built-in structured logging instead of the logstash encoder** that ADR-24 names. The output and the MDC behaviour are the same, with one dependency fewer. This deviation is recorded in [ADR-24](../adr/ADR-24.md). JSON is a profile, not the default, because humans read local console output.
- **`/actuator/prometheus` is unauthenticated** on the application port, which keeps local scraping trivial. In production it belongs on a separate management port (`management.server.port`) reachable only by the scraper. The metrics contain no personal data (see cardinality), which limits the damage if it is exposed.
- **State gauges query Postgres at scrape time** (stuck, in-flight, outbox, holds). That gives always-correct numbers with no in-memory bookkeeping, at the cost of five cheap indexed counts per scrape per instance. With many instances, one exporter should own them.
- **Payment operations are counted after commit,** through a transaction synchronization. Counting inside the transaction would count operations that were rolled back, and the metric would disagree with the database.
- **The wallet lock timer measures the whole `SELECT ... FOR UPDATE`.** Without contention that is the query time (well under a millisecond). Under contention it is dominated by the wait. Postgres's own lock-wait statistics would be more exact, but they need `pg_stat_activity` sampling.
- **No tracing yet:** see above. The MDC ids give most of the debugging value for a three-service system. Tracing pays off once request fan-out grows.
