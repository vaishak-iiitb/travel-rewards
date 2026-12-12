#!/usr/bin/env bash
# S13 demo: a user earns coins from simulated card spend, reads them through the API, and a
# stand-in for booking-service reserves and commits some of them with an Idempotency-Key.
#
# Everything is simulated: no real cards, money or airline. Prerequisites:
#   make up && make keys && make build
#   AUTH_KEYS_DIR=ops/keys java -jar rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar
# Tools: curl, jq, openssl, java. Expected output: docs/notes/rest-api-design.md ("Demo").
set -euo pipefail

BASE=${BASE:-http://localhost:8081}
KEYS_DIR=${AUTH_KEYS_DIR:-ops/keys}
SIM_JAR=${SIM_JAR:-spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar}
KAFKA=${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}

for tool in curl jq openssl java; do
  command -v "$tool" >/dev/null || { echo "missing tool: $tool" >&2; exit 1; }
done
[ -f "$SIM_JAR" ] || { echo "build first: make build ($SIM_JAR missing)" >&2; exit 1; }
[ -f "$KEYS_DIR/service-jwt-private.pem" ] || { echo "no keys: run make keys" >&2; exit 1; }

step() { printf '\n== %s\n' "$*"; }

step "Register and log in a demo user"
EMAIL="demo-$(date +%s)@example.test"
curl -fsS -X POST "$BASE/api/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"correct horse battery\"}" | jq .
LOGIN=$(curl -fsS -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"correct horse battery\"}")
TOKEN=$(jq -r .access_token <<<"$LOGIN")
USER_ID=$(jq -r .user_id <<<"$LOGIN")
echo "user_id=$USER_ID"
AUTH=(-H "Authorization: Bearer $TOKEN")

step "Publish 20 simulated card transactions for this user (20% duplicate deliveries, no refunds)"
java -jar "$SIM_JAR" --bootstrap-servers="$KAFKA" --user-ids="$USER_ID" --count=20 \
  --duplicate-pct=0.2 --refund-pct=0 --out-of-order-pct=0 --seed=7 | tail -n 3

step "Wait for the consumer to credit coins"
for _ in $(seq 1 60); do
  AVAILABLE=$(curl -fsS "${AUTH[@]}" "$BASE/api/wallet" | jq .available)
  [ "$AVAILABLE" -gt 0 ] && break
  sleep 1
done
curl -fsS "${AUTH[@]}" "$BASE/api/wallet" | jq .

step "Lots (FEFO order)"
curl -fsS "${AUTH[@]}" "$BASE/api/wallet/lots?limit=3" | jq .

step "Transactions, first page of 3, then the next page via next_cursor"
PAGE=$(curl -fsS "${AUTH[@]}" "$BASE/api/transactions?limit=3")
jq '{items: [.items[] | {external_txn_id, category, amount_paise, status, coins_earned}], next_cursor}' <<<"$PAGE"
CURSOR=$(jq -r .next_cursor <<<"$PAGE")
curl -fsS "${AUTH[@]}" "$BASE/api/transactions?limit=3&cursor=$CURSOR" | jq '[.items[] | .external_txn_id]'

step "Statement, newest 5 entries"
curl -fsS "${AUTH[@]}" "$BASE/api/ledger/statement?limit=5" | jq '.items | map({type, coins_delta, reference})'

step "booking-service stand-in reserves 10 coins (Idempotency-Key), then retries the same call"
SVC=$(AUTH_KEYS_DIR="$KEYS_DIR" "$(dirname "$0")/service-token.sh")
KEY=$(uuidgen)
BOOKING="demo-booking-$(date +%s)"
BODY="{\"user_id\":\"$USER_ID\",\"amount\":10,\"booking_ref\":\"$BOOKING\"}"
for attempt in first retry; do
  echo "-- $attempt"
  curl -sS -D - -o /tmp/demo-reserve.$$ -X POST "$BASE/internal/reservations" \
    -H "Authorization: Bearer $SVC" -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' -d "$BODY" \
    | grep -iE '^(HTTP|idempotent-replayed)'
  jq -c . /tmp/demo-reserve.$$
done
RES_ID=$(jq -r .reservation_id /tmp/demo-reserve.$$)
rm -f /tmp/demo-reserve.$$
curl -fsS "${AUTH[@]}" "$BASE/api/wallet" | jq '{available, reserved}'

step "Commit the reservation (coins are spent)"
curl -fsS -X POST "$BASE/internal/reservations/$RES_ID/commit" \
  -H "Authorization: Bearer $SVC" -H "Idempotency-Key: $(uuidgen)" | jq -c .
curl -fsS "${AUTH[@]}" "$BASE/api/wallet" | jq '{available, reserved}'
curl -fsS "${AUTH[@]}" "$BASE/api/ledger/statement?limit=1" | jq -c '.items[0] | {type, coins_delta, reference}'

step "Errors are problem+json with an error_code"
curl -sS "$BASE/api/wallet" | jq -c '{status, error_code}'
curl -sS -X POST "$BASE/internal/reservations" -H "Authorization: Bearer $SVC" -H "Idempotency-Key: $(uuidgen)" \
  -H 'Content-Type: application/json' -d "{\"user_id\":\"$USER_ID\",\"amount\":100000000,\"booking_ref\":\"too-much-$(date +%s)\"}" \
  | jq -c '{status, error_code}'
curl -sS -X POST "$BASE/internal/reservations" -H "Authorization: Bearer $SVC" \
  -H 'Content-Type: application/json' -d "$BODY" | jq -c '{status, error_code}'
