// S26: create a booking and follow its saga to the end.
// One iteration = POST /api/bookings (1 passenger, COINS coins + the rest by simulated card token), then
// poll GET /api/bookings/{id} every POLL_MS until it leaves PENDING (or 20 s). Records:
//   http_req_duration{name:create}  accept latency (the 202), NFR: p95 < 300 ms
//   saga_completion                 POST start -> terminal status seen by the client (+ up to POLL_MS), NFR: p95 < 3 s
//   bookings_confirmed / bookings_failed / bookings_unfinished / sold_out / insufficient_coins
// Needs load-tests/.data/users.json from scripts/loadtest-prepare.sh, and the services started with
// SPRING_PROFILES_ACTIVE=loadtest (raised rate limits).
//   k6 run -e SCENARIO=ramp -e RATE=20 load-tests/create-booking.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BOOKING, REWARDS, ROUTES, JSON_HEADERS, dateIn, scenarios, thresholds, uuid } from './lib/common.js';

const USERS = JSON.parse(open('./.data/users.json'));
const COINS = Number(__ENV.COINS || 1);
const POLL_MS = Number(__ENV.POLL_MS || 200);
// POLL=0: POST only (pure open model); measure saga completion server-side with scripts/saga-latency.sh.
// Polling ties up a VU and a booking DB connection per in-flight saga, so once sagas slow down the
// pollers multiply and the load generator itself becomes the bottleneck (docs/benchmarks.md).
const POLL = (__ENV.POLL || '1') !== '0';

const sagaCompletion = new Trend('saga_completion', true);
const confirmed = new Counter('bookings_confirmed');
const failed = new Counter('bookings_failed');
const unfinished = new Counter('bookings_unfinished');
const soldOut = new Counter('sold_out');
const noCoins = new Counter('insufficient_coins');

export const options = {
  scenarios: scenarios(10),
  setupTimeout: '5m',
  thresholds: thresholds(Object.assign({
    'http_req_failed{name:create}': ['rate<0.01'],
    'http_req_duration{name:create}': ['p(95)<300'],
  }, POLL ? { saga_completion: ['p(95)<3000'], bookings_unfinished: ['count==0'] } : {})),
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const tokens = USERS.map((u) => {
    const r = http.post(`${REWARDS}/api/auth/login`, JSON.stringify({ email: u.email, password: u.password }),
      { headers: JSON_HEADERS, tags: { name: 'setup' } });
    if (r.status !== 200) throw new Error(`login ${u.email}: ${r.status} ${r.body}`);
    return r.json('access_token');
  });
  // Spread bookings over many buckets: every economy fare on every route, days 2..31.
  const buckets = [];
  for (const [o, d] of ROUTES) {
    for (let day = 2; day <= 31; day++) {
      const r = http.get(`${BOOKING}/api/flights/search?origin=${o}&destination=${d}&date=${dateIn(day)}&size=50`,
        { tags: { name: 'setup' } });
      if (r.status !== 200) continue;
      for (const item of r.json('items')) {
        for (const f of item.fares) {
          if (f.seats_available > 0) buckets.push(f.fare_bucket_id);
        }
      }
    }
  }
  if (buckets.length === 0) throw new Error('no fare buckets found');
  console.log(`setup: ${tokens.length} users, ${buckets.length} fare buckets`);
  return { tokens, buckets };
}

export default function (data) {
  const token = data.tokens[Math.floor(Math.random() * data.tokens.length)];
  const bucket = data.buckets[Math.floor(Math.random() * data.buckets.length)];
  const auth = { Authorization: `Bearer ${token}` };
  const body = JSON.stringify({
    fare_bucket_id: bucket, coins_to_use: COINS, card_token: 'tok_visa',
    passengers: [{ first_name: 'Load', last_name: 'Test', dob: '1990-01-01', gender: 'F' }],
  });
  const started = Date.now();
  const res = http.post(`${BOOKING}/api/bookings`, body, {
    headers: { ...JSON_HEADERS, ...auth, 'Idempotency-Key': uuid() },
    tags: { name: 'create' },
    responseCallback: http.expectedStatuses(202, 409),
  });
  if (res.status === 409) {
    // a business answer, not a failure; INSUFFICIENT_COINS means the test users need more coins
    (res.json('error_code') === 'INSUFFICIENT_COINS' ? noCoins : soldOut).add(1);
    return;
  }
  if (!check(res, { 'create 202': (r) => r.status === 202 })) return;
  if (!POLL) return;
  const id = res.json('id');
  while (Date.now() - started < 20000) {
    sleep(POLL_MS / 1000);
    const g = http.get(`${BOOKING}/api/bookings/${id}`, { headers: auth, tags: { name: 'poll' } });
    const status = g.status === 200 ? g.json('status') : 'PENDING';
    if (status !== 'PENDING') {
      sagaCompletion.add(Date.now() - started);
      (status === 'CONFIRMED' ? confirmed : failed).add(1);
      return;
    }
  }
  unfinished.add(1);
}
