// S26: public flight search. One iteration = one GET /api/flights/search for a random seeded route and a
// random date 1..DAYS ahead. With DAYS=30 there are 11 x 30 = 330 distinct cache keys (search:v1:...).
//   k6 run -e SCENARIO=ramp -e RATE=200 load-tests/search.js
import http from 'k6/http';
import { check } from 'k6';
import { BOOKING, ROUTES, dateIn, scenarios, thresholds } from './lib/common.js';

const DAYS = Number(__ENV.DAYS || 30);

export const options = {
  scenarios: scenarios(100),
  thresholds: thresholds({
    http_req_failed: ['rate<0.01'],
    'http_req_duration{name:search}': ['p(95)<250'],   // our own target: no NFR names search latency
  }),
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  const [o, d] = ROUTES[Math.floor(Math.random() * ROUTES.length)];
  const date = dateIn(1 + Math.floor(Math.random() * DAYS));
  const res = http.get(`${BOOKING}/api/flights/search?origin=${o}&destination=${d}&date=${date}`, { tags: { name: 'search' } });
  check(res, { 'search 200': (r) => r.status === 200 });
}
