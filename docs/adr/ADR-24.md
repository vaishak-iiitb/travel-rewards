# ADR-24 Observability: Micrometer + Prometheus + Grafana + structured logs

**Decision:** Each service exposes Micrometer metrics at `/actuator/prometheus`. Every metric is labelled `application=<service>`, and histograms are published for HTTP server requests, saga steps and the wallet lock. The metrics cover RED per endpoint; saga step duration and outcomes; outbox lag; consumer lag; hold sweeps; DLQ and consumer outcomes; wallet-lock wait; and reconciliation mismatches. Logs become JSON under the `json-logs` profile, with the MDC keys `correlationId`, `userId`, `sagaId` and `bookingId`. Personal data and secrets are never logged: request records redact themselves in `toString()`, and tests assert that no names, birth dates, card tokens, emails or passwords appear in the output. Prometheus and Grafana run as provisioned containers (`make obs-up`). There is one dashboard per concern: services (RED + USE), and business and saga. Alert rules page on symptoms and broken invariants.

**Deviations from the blueprint's ADR-24 (S24):**
- **Spring Boot's built-in structured logging** (`logging.structured.format.console: logstash`, available since Boot 3.4) instead of Logback with the logstash encoder. The JSON shape and the MDC handling are the same, with one dependency fewer and nothing to configure in XML.
- **One services dashboard with a service variable** instead of one dashboard per service. The RED and USE panels are identical for every service; business metrics live on the business and saga board.
- **Tracing is documented, not wired.** The blueprint marks it a stretch. The OpenTelemetry Java agent recipe is in docs/notes/observability.md and is untested.

**Chosen over:**
- Logs-only (metrics derived from logs): no cheap aggregation or alerting, and the cost grows with traffic.
- StatsD or a push gateway: Prometheus pull fits long-running services, and scrape failures are themselves a signal.
- Summaries for latency: their quantiles cannot be aggregated across instances.

**When the alternative wins:** a vendor APM (Datadog, New Relic) gives tracing, metrics and logs correlated out of the box, which pays off once a team would otherwise maintain this stack. Short-lived jobs suit a push model better.

See docs/notes/observability.md.
