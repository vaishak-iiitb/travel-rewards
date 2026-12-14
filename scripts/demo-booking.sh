#!/usr/bin/env bash
# A user earns coins, finds a flight, and books it paying part in coins, with an Idempotency-Key.
# The booking is accepted (202, PENDING); the saga then holds seats, reserves coins, authorizes the
# card, issues the ticket, commits the coins and captures the payment, ending CONFIRMED (S22).
#
# Everything is simulated: no real cards, money or airline. Prerequisites:
#   make up && make keys && make build
#   AUTH_KEYS_DIR=ops/keys java -jar rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar
#   java -jar payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar
#   AUTH_KEYS_DIR=ops/keys java -jar booking-service/target/booking-service-0.1.0-SNAPSHOT.jar
# Tools: curl, jq, java. Expected output: docs/notes/api-idempotency.md ("Demo").
set -euo pipefail

REWARDS=${REWARDS:-http://localhost:8081}
BOOKING=${BOOKING:-http://localhost:8082}
SIM_JAR=${SIM_JAR:-spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar}
KAFKA=${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}

for tool in curl jq java; do
  command -v "$tool" >/dev/null || { echo "missing tool: $tool" >&2; exit 1; }
done
[ -f "$SIM_JAR" ] || { echo "build first: make build ($SIM_JAR missing)" >&2; exit 1; }

step() { printf '\n== %s\n' "$*"; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

step "Register, log in, and earn coins from 20 simulated card transactions"
EMAIL="booker-$(date +%s)@example.test"
curl -fsS -X POST "$REWARDS/api/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"correct horse battery\"}" >/dev/null
LOGIN=$(curl -fsS -X POST "$REWARDS/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"correct horse battery\"}")
TOKEN=$(jq -r .access_token <<<"$LOGIN")
USER_ID=$(jq -r .user_id <<<"$LOGIN")
AUTH=(-H "Authorization: Bearer $TOKEN")
java -jar "$SIM_JAR" --bootstrap-servers="$KAFKA" --user-ids="$USER_ID" --count=20 \
  --duplicate-pct=0 --refund-pct=0 --out-of-order-pct=0 --seed=7 >/dev/null
wallet() { curl -fsS "${AUTH[@]}" "$REWARDS/api/wallet" | jq .available; }
# wait until the consumer has credited everything: the balance is > 0 and unchanged for 3 s
PREV=-1
for _ in $(seq 1 60); do
  AVAILABLE=$(wallet)
  [ "$AVAILABLE" -gt 0 ] && [ "$AVAILABLE" = "$PREV" ] && break
  PREV=$AVAILABLE
  sleep 3
done
echo "user_id=$USER_ID available_coins=$AVAILABLE"

step "Search DEL -> BOM a week from today (public, no token)"
DATE=$(date -v+7d +%F 2>/dev/null || date -d '+7 days' +%F)
SEARCH=$(curl -fsS "$BOOKING/api/flights/search?origin=DEL&destination=BOM&date=$DATE&passengers=2&sort=price")
jq -c '.items[0] | {flight_no, departure_at, cheapest: .fares[0] | {fare_class, price_paise, fare_bucket_id}}' <<<"$SEARCH"
BUCKET=$(jq -r '.items[0].fares[0].fare_bucket_id' <<<"$SEARCH")
PRICE=$(jq -r '.items[0].fares[0].price_paise' <<<"$SEARCH")
COINS=$(( AVAILABLE < PRICE * 2 / 100 ? AVAILABLE : PRICE * 2 / 100 ))

body() {
  cat <<JSON
{"fare_bucket_id":"$BUCKET","coins_to_use":$1,"card_token":"tok_visa",
 "passengers":[{"first_name":"Asha","last_name":"Rao","dob":"1990-04-12","gender":"F"},
               {"first_name":"Ravi","last_name":"Rao","dob":"1988-11-03","gender":"M"}]}
JSON
}

step "Book 2 seats paying $COINS coins + the rest by (simulated) card, then retry with the same key"
KEY=$(uuidgen)
for attempt in first retry; do
  echo "-- $attempt"
  curl -sS -D "$TMP/h" -o "$TMP/b" -X POST "$BOOKING/api/bookings" "${AUTH[@]}" \
    -H "Idempotency-Key: $KEY" -H 'Content-Type: application/json' -d "$(body "$COINS")"
  grep -iE '^(HTTP|idempotent-replayed|location)' "$TMP/h"
  jq -c '{id, status, total_paise, coins_used, cash_paise, saga: .saga.state}' "$TMP/b"
done
ID=$(jq -r .id "$TMP/b")

step "Wait for the saga to finish"
for _ in $(seq 1 60); do
  STATUS=$(curl -fsS "${AUTH[@]}" "$BOOKING/api/bookings/$ID" | jq -r .status)
  [ "$STATUS" != "PENDING" ] && break
  sleep 0.5
done
echo "status=$STATUS"

step "The booking, as its owner sees it"
curl -fsS "${AUTH[@]}" "$BOOKING/api/bookings/$ID" | jq '{id, status, pnr, flight: .flight.flight_no, passengers: [.passengers[].first_name], saga: .saga.state, timeline: [.timeline[] | "\(.step) \(.direction) \(.outcome)"]}'
echo "wallet after: $(curl -fsS "${AUTH[@]}" "$REWARDS/api/wallet" | jq -c '{available, reserved}')"

step "History (newest first)"
curl -fsS "${AUTH[@]}" "$BOOKING/api/bookings?limit=5" | jq -c '{items: [.items[] | {id, status, flight_no}], next_cursor}'

step "Errors are problem+json with an error_code"
echo "-- same key, different body:"
curl -sS -X POST "$BOOKING/api/bookings" "${AUTH[@]}" -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' -d "$(body 0)" | jq -c '{status, error_code}'
echo "-- more coins than the wallet holds:"
curl -sS -X POST "$BOOKING/api/bookings" "${AUTH[@]}" -H "Idempotency-Key: $(uuidgen)" \
  -H 'Content-Type: application/json' -d "$(body $(( $(wallet) + 1 )))" | jq -c '{status, error_code, detail}'
echo "-- no token:"
curl -sS "$BOOKING/api/bookings/$ID" | jq -c '{status, error_code}'
