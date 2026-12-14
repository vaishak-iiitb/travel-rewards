# S32: README, architecture, ADRs, runbook

## What was built
- **README:**
  - a pitch and a one-diagram overview;
  - the six invariants, with how each is enforced and proven;
  - a quick start (`make up`, `make keys`, `make build`, `make run`, demo);
  - measured results with caveats, non-goals, and known limitations.
- **docs/architecture.md:** context, containers, the earn sequence, the card transaction state machine, the booking saga sequence and state machine (with the persisted state names), seat inventory, and a reliability table.
- **docs/adr/:** all 31 ADR files. New in S32: 03-11 and 27. Each states the decision as built, the alternatives, when they would win, and any deviation from the blueprint. For example, ADR-09 says rules load at startup only; ADR-27 says the Flutter client was not built.
- **docs/runbook.md:** one procedure per Prometheus alert (stuck saga, reconciliation mismatch, outbox lag, consumer lag, error rate), plus the DLQ, rate limiting and the inventory check. Every SQL statement was run against the live schemas.
- **docs/repo-structure.md, docs/api/README.md** (API index) and **docs/glossary.md**.
- **The fresh-clone check** found that `cd <module> && mvn spring-boot:run` fails on a clean machine (the sibling SNAPSHOTs are not installed). Fixed in `f2d107e` with `make run` / `make stop`.

## Design choices and trade-offs
- **Diagrams in Mermaid, in Markdown.** They render on GitHub, diff in review and live next to the code they describe. The cost is less layout control than a drawing tool.
- **ADRs describe what was built, not what was planned.** Where the code deviates from the blueprint, the ADR says so: ADR-09 (no rule refresh), ADR-24 (Boot structured logging), ADR-25 (ArchUnit core) and ADR-27 (not built). An ADR that disagrees with the code is worse than none.
- **The runbook reports and diagnoses; humans decide repairs.** It never edits the ledger, the seat counters or saga states by hand. Every procedure goes through the service, or through a new balanced journal, so the invariants and the audit trail survive the incident.
- **The README leads with limitations it can measure.** The saga throughput ceiling and the post-pivot stuck cases are stated with numbers and links, because a reviewer who finds them alone trusts the rest less.
- **The fresh-clone check is done for real, not assumed.** It caught a broken quick start that every earlier session had missed, because their machine always had the modules built.

## Lessons
- `docker-compose.yml` pins `name: travel-rewards`, so a clone of the repository is the **same** Compose project. The first fresh-clone attempt reused the original database volume, and its `docker compose down -v` deleted that volume (local load-test and demo data only; no code). For a truly separate environment, use `docker compose -p <name>` with the original stopped. The demo was then re-run on the genuinely empty volume: migrations from scratch, seeding, and a CONFIRMED booking.
