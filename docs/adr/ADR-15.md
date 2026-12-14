# ADR-15 Orchestrated saga with a pivot

**Decision:** A booking is an orchestrated saga driven from the database (`saga_instances` + `saga_step_log`). The steps are: hold inventory, reserve coins, authorize payment (all three compensable), issue ticket (the pivot), commit coins, capture payment (both retriable). A failure before the pivot compensates the completed steps in reverse order. After the pivot the saga only goes forward, retrying until it succeeds. Coins and payment use TCC-style semantics inside the saga: reserve/commit/release and authorize/capture/void.

**Implementation notes (S19):**
- States are an enum, and the legal moves are a pure function (`SagaTransitions`), table-tested over every pair. A definitive failure compensates from the *previous* step. When retries run out (outcome unknown), the uncertain step is compensated *too*.
- Each step is claimed (version bump plus a 30 s lease), run outside any transaction, and recorded under a version guard together with its log row. A crashed worker's saga becomes due again when the lease ends; a stale worker's result is refused.
- **Deviations from the blueprint's step table:**
  - "Create booking" (S1) and "Mark CONFIRMED" (S8) are not separate steps. The booking row is written with the saga row (S18), and the booking's final status is written in the same transaction that moves the saga to CONFIRMED or COMPENSATED.
  - The saga has no `FAILED` state: a failed booking's saga ends `COMPENSATED`. V005 replaces the due-index predicate accordingly.

**Chosen over:**
- 2PC/XA: it blocks participants on the coordinator, and nothing here speaks it.
- Choreography: the flow and its compensation order would be implicit across three services.
- TCC everywhere: it is used only where the domain already has reserve/confirm/cancel.
- A workflow engine (Temporal, Camunda): one more piece of infrastructure, and it would hide the mechanics this project exists to show.

**When the alternative wins:** choreography suits short, mostly linear flows owned by different teams, where no single service should know the whole process. A workflow engine wins once there are many long-running flows with timers, versioning and human steps.

See docs/notes/saga-theory.md.

**Addendum (S27): cancellation of a confirmed booking.** A fourth step kind, `CANCEL`, has three steps: refund payment, refund coins, release seats. These steps run only when a CONFIRMED booking is cancelled, and each is retried until it succeeds. The booking's own saga row is reopened out of CONFIRMED into `CANCELLING_*` states and ends `CANCELLED`. No second saga is created. `SagaTransitions.cancel(CONFIRMED)` is the only legal way out of CONFIRMED. Details and trade-offs: docs/notes/cancellation.md.

