# Demo script

This walkthrough takes about 15 minutes and shows the system doing the right thing when things go wrong. Everything is simulated: card transactions, the card gateway, money and flights. Nothing touches a real card network, airline or GDS.

## 0. Set up (once)

```bash
make up            # Postgres, Redis, Kafka, Kafka UI (http://localhost:8090)
make keys          # local RS256 keys into ops/keys (gitignored)
make build
# three terminals:
AUTH_KEYS_DIR=ops/keys java -jar rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar      # :8081
java -jar payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar                          # :8083
AUTH_KEYS_DIR=ops/keys java -jar booking-service/target/booking-service-0.1.0-SNAPSHOT.jar      # :8082
```

## 1. Earn coins, then book with coins plus a card (2 min)

```bash
./scripts/demo-booking.sh
```

What to point at, from a real run on 2026-12-13:
- **Earning.** 20 simulated card transactions go through Kafka into rewards, and the wallet settles at 263 coins.
- **Idempotency.** The first POST returns `202`, `Idempotent-Replayed: false`. The retry with the same key returns the same booking id and `Idempotent-Replayed: true`. The retry did not create a second booking.
- **The saga.** The booking goes from PENDING to CONFIRMED, PNR `EKSNZ9`, in about a second. The timeline shows the six steps in order, each `STARTED` then `SUCCEEDED`: hold seats, reserve coins, authorize, issue ticket (the pivot), commit coins, capture.
- **The wallet** after the booking: `{"available":0,"reserved":0}`. All 263 coins were redeemed.
- **Errors are problem+json with an `error_code`:** a reused key with a different body, more coins than the wallet holds, no token.

Optional: show the `booking.confirmed` event on topic `booking.events.v1` in Kafka UI.

## 2. A declined card undoes everything (1 min)

Book again with `"card_token":"tok_decline_insufficient_funds"`. The booking ends `FAILED` with `failure_reason: "PAYMENT_DECLINED: insufficient_funds"`. The timeline shows the forward steps, then `COMPENSATE` for the coins and the seats. The wallet is back where it was, and so are the seats.

## 3. Payment chaos (3 min)

The simulator injects faults on request (`docs/api/payments.md`). Leave `PAYMENT_API_KEY` unset locally and the admin API needs no key.

```bash
# A lost response: the authorization commits, but the answer is held past booking's 2 s read timeout
curl -s -X PUT localhost:8083/admin/chaos -H 'Content-Type: application/json' \
  -d '{"drop_response_pct":1.0,"drop_response_hold_ms":4000,"seed":1}'
# ... book (cash only) ... watch AUTHORIZE_PAYMENT go RETRYING in the timeline ...
curl -s -X POST localhost:8083/admin/chaos/reset
```

After the reset, the next retry sends the same Idempotency-Key and gets the stored result. The booking confirms, and `payment_db` has **one** payment for it, not one per attempt. That is the exactly-once *effect*; delivery itself was at-least-once.

## 4. Kill things (3 min)

- **Kill booking-service mid-saga** (Ctrl-C will not do: use `kill -9 <pid>` while a step is slow, for example with payment `latency_ms: 1500`, just under booking's 2 s read timeout), then start it again. Within the lease (30 s) the recovery runner picks the saga up and finishes it: CONFIRMED, one payment, one ticket per passenger.
- **Stop rewards**, then book a cash-only flight. It confirms: rewards is not on that path. A booking with coins waits in compensation (PENDING) until rewards is back, then ends FAILED with nothing held.
- **Stop Kafka** (`docker compose stop kafka`). Bookings still confirm. Their events wait in the outbox and are published when Kafka returns.

## 5. The proof: the e2e suite (4 min)

```bash
make e2e
```

This runs 19 scenarios against the real jars, including `kill -9`, SIGSTOP hangs, chaos, a frozen Kafka and 10 buyers for 3 seats. After each one, it checks all six invariants across the three databases. Show `e2e-tests/target/e2e-report.md` (a kept copy is [e2e-report.md](e2e-report.md)), then the `E99` rows: the checker catches deliberate corruption, so the green rows mean something.

## Talking points

- Why a saga, and why the pivot is a local transaction: [notes/saga-theory.md](notes/saga-theory.md), [notes/saga-steps.md](notes/saga-steps.md).
- What happens if a worker dies at each point: [notes/saga-recovery.md](notes/saga-recovery.md).
- The failure catalog, with detection and mitigation: [failure-modes.md](failure-modes.md).
- Known limits, stated plainly. No load numbers yet (S26). No load shedding (S25). Stuck sagas after an hour-long rewards outage need an operator.
