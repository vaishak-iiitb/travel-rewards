#!/usr/bin/env bash
# Start or stop the three service jars in the background (make run/stop, S26 load tests, CI smoke).
#   scripts/services.sh start   # needs make up, make keys, make build
#   scripts/services.sh stop    # stops only the PIDs this script started
# Logs and PID files in .run/ (gitignored). SPRING_PROFILES_ACTIVE defaults to loadtest (raised rate
# limits); make run passes the default profile. Extra args per service:
#   REWARDS_ARGS, BOOKING_ARGS, PAYMENT_ARGS (e.g. BOOKING_ARGS=--booking.search.cache-enabled=false)
set -euo pipefail
cd "$(dirname "$0")/.."
RUN=.run
mkdir -p "$RUN"
export AUTH_KEYS_DIR=${AUTH_KEYS_DIR:-$PWD/ops/keys}
export SPRING_PROFILES_ACTIVE=${SPRING_PROFILES_ACTIVE:-loadtest}
JAVA_OPTS=${JAVA_OPTS:--Xmx512m}

start_one() { # name jar port args
  local name=$1 jar=$2 port=$3 args=$4
  [ -f "$jar" ] || { echo "missing $jar: run make build" >&2; exit 1; }
  # shellcheck disable=SC2086
  nohup java $JAVA_OPTS -jar "$jar" $args > "$RUN/$name.log" 2>&1 &
  echo $! > "$RUN/$name.pid"
  echo "$name pid $(cat "$RUN/$name.pid") port $port (log $RUN/$name.log)"
}

wait_healthy() { # name port
  for _ in $(seq 1 120); do
    if curl -fsS "http://localhost:$2/actuator/health" >/dev/null 2>&1; then echo "$1 up"; return 0; fi
    sleep 1
  done
  echo "$1 did not become healthy; see $RUN/$1.log" >&2
  return 1
}

case "${1:-}" in
  start)
    start_one rewards rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar 8081 "${REWARDS_ARGS:-}"
    start_one payment payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar 8083 "${PAYMENT_ARGS:-}"
    start_one booking booking-service/target/booking-service-0.1.0-SNAPSHOT.jar 8082 "${BOOKING_ARGS:-}"
    wait_healthy rewards 8081 && wait_healthy payment 8083 && wait_healthy booking 8082
    ;;
  stop)
    for name in booking payment rewards; do
      if [ -f "$RUN/$name.pid" ]; then
        kill "$(cat "$RUN/$name.pid")" 2>/dev/null || true
        rm -f "$RUN/$name.pid"
        echo "$name stopped"
      fi
    done
    ;;
  *) echo "usage: $0 start|stop" >&2; exit 2 ;;
esac
