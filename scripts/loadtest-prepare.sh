#!/usr/bin/env bash
# Create USERS test users (default 50) with coins, for load-tests/create-booking.js.
# Writes load-tests/.data/users.json ([{email, password, user_id}], gitignored).
# Needs rewards running with SPRING_PROFILES_ACTIVE=loadtest (else registration is limited to 5/min per IP),
# Kafka up, and the spend-simulator jar built. Coins come from TXNS_PER_USER simulated card transactions.
set -euo pipefail
cd "$(dirname "$0")/.."
REWARDS=${REWARDS:-http://localhost:8081}
USERS=${USERS:-50}
TXNS_PER_USER=${TXNS_PER_USER:-10}
SIM_JAR=spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar
OUT=load-tests/.data/users.json
PASSWORD="load-test-password-1"
mkdir -p load-tests/.data
RUN_ID=$(date +%s)

ids=()
json="["
for i in $(seq 1 "$USERS"); do
  email="load-$RUN_ID-$i@example.test"
  id=$(curl -fsS -X POST "$REWARDS/api/auth/register" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$email\",\"password\":\"$PASSWORD\"}" | jq -r .user_id)
  ids+=("$id")
  [ "$i" -gt 1 ] && json+=","
  json+="{\"email\":\"$email\",\"password\":\"$PASSWORD\",\"user_id\":\"$id\"}"
done
json+="]"
echo "$json" > "$OUT"
echo "registered $USERS users -> $OUT"

joined=$(IFS=,; echo "${ids[*]}")
java -jar "$SIM_JAR" --bootstrap-servers="${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}" --user-ids="$joined" \
  --count=$((USERS * TXNS_PER_USER)) --duplicate-pct=0 --refund-pct=0 --out-of-order-pct=0 --seed=26 | head -1

# wait until the last user's wallet stops changing (the consumer is done with this batch)
TOKEN=$(curl -fsS -X POST "$REWARDS/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"load-$RUN_ID-$USERS@example.test\",\"password\":\"$PASSWORD\"}" | jq -r .access_token)
prev=-1
for _ in $(seq 1 60); do
  now=$(curl -fsS -H "Authorization: Bearer $TOKEN" "$REWARDS/api/wallet" | jq .available)
  [ "$now" -gt 0 ] && [ "$now" = "$prev" ] && break
  prev=$now
  sleep 2
done
echo "coins earned (last user): $now"
