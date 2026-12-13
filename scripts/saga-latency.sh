#!/usr/bin/env bash
# Server-side saga duration for bookings created since $1 (an ISO timestamp, default: last 10 minutes):
# terminal saga_instances.updated_at - bookings.created_at, from booking_db. Complements k6's
# client-side saga_completion, which is quantised by its poll interval.
set -euo pipefail
SINCE=${1:-$(date -u -v-10M +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -d '-10 min' +%Y-%m-%dT%H:%M:%SZ)}
docker exec tr-postgres psql -U postgres -d booking_db -c "
SELECT b.status, COUNT(*) AS bookings,
       ROUND(percentile_cont(0.50) WITHIN GROUP (ORDER BY ms)::numeric) AS p50_ms,
       ROUND(percentile_cont(0.95) WITHIN GROUP (ORDER BY ms)::numeric) AS p95_ms,
       ROUND(percentile_cont(0.99) WITHIN GROUP (ORDER BY ms)::numeric) AS p99_ms,
       ROUND(MAX(ms)::numeric) AS max_ms
FROM (SELECT b.id, b.status, EXTRACT(EPOCH FROM s.updated_at - b.created_at) * 1000 AS ms
      FROM bookings b JOIN saga_instances s ON s.booking_id = b.id
      WHERE b.created_at >= '$SINCE' AND s.state IN ('CONFIRMED', 'COMPENSATED')) b
GROUP BY b.status ORDER BY b.status;
SELECT COUNT(*) AS not_finished FROM bookings WHERE created_at >= '$SINCE' AND status = 'PENDING';"
