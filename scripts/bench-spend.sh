#!/usr/bin/env bash
# S26 spend-event throughput: publish COUNT card transactions (about 2 events each) with the
# spend-simulator, then measure how fast rewards consumed them, from rewards_db.processed_messages:
#   consume rate = events processed in this run / (last processed_at - first processed_at)
# k6 has no Kafka client without the xk6-kafka extension, so the simulator is the producer here.
# Needs rewards running and load-tests/.data/users.json (scripts/loadtest-prepare.sh).
set -euo pipefail
cd "$(dirname "$0")/.."
COUNT=${COUNT:-5000}
SIM_JAR=spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar
PG="docker exec tr-postgres psql -U postgres -d rewards_db -tA -c"
ids=$(jq -r '[.[].user_id] | join(",")' load-tests/.data/users.json)

before=$($PG "SELECT COUNT(*) FROM processed_messages")
since=$($PG "SELECT now()")
t0=$(python3 -c 'import time; print(time.time())')
published=$(java -jar "$SIM_JAR" --bootstrap-servers="${KAFKA_BOOTSTRAP_SERVERS:-localhost:9092}" --user-ids="$ids" \
  --count="$COUNT" --duplicate-pct=0 --refund-pct=0 --out-of-order-pct=0 --seed="${SEED:-42}" \
  | sed -n 's/^Published \([0-9]*\) events.*/\1/p')
t1=$(python3 -c 'import time; print(time.time())')
echo "published $published events for $COUNT transactions in $(python3 -c "print(round($t1-$t0,2))") s (simulator wall time incl. JVM start)"

for _ in $(seq 1 600); do
  done_now=$(( $($PG "SELECT COUNT(*) FROM processed_messages") - before ))
  [ "$done_now" -ge "$published" ] && break
  sleep 1
done
$PG "SELECT COUNT(*) AS events,
            ROUND(EXTRACT(EPOCH FROM MAX(processed_at) - MIN(processed_at))::numeric, 2) AS seconds,
            ROUND(COUNT(*) / NULLIF(EXTRACT(EPOCH FROM MAX(processed_at) - MIN(processed_at)), 0)::numeric, 1) AS events_per_s
     FROM processed_messages WHERE processed_at >= '$since'" | awk -F'|' '{print "consumed " $1 " events in " $2 " s = " $3 " events/s"}'
