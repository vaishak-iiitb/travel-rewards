// Shared settings for the k6 scripts (S26). Everything is simulated: no real flights, cards or money.
export const REWARDS = __ENV.REWARDS || 'http://localhost:8081';
export const BOOKING = __ENV.BOOKING || 'http://localhost:8082';

// Seeded routes (booking V003).
export const ROUTES = [
  ['BLR', 'BOM'], ['BLR', 'DEL'], ['BLR', 'MAA'], ['BOM', 'BLR'], ['BOM', 'DEL'], ['DEL', 'BLR'],
  ['DEL', 'BOM'], ['DEL', 'GOI'], ['GOI', 'DEL'], ['HYD', 'CCU'], ['MAA', 'BLR'],
];

export const SMOKE = (__ENV.SCENARIO || 'smoke') === 'smoke';

/**
 * Smoke runs (CI) check behaviour only: every check passes and nothing errors. Latency thresholds apply
 * to real runs; a handful of requests against a cold JVM says nothing about latency.
 */
export function thresholds(latency) {
  return SMOKE ? { checks: ['rate==1'], http_req_failed: ['rate==0'] } : latency;
}

export const JSON_HEADERS = { 'Content-Type': 'application/json' };

/** YYYY-MM-DD, `days` from today (local machine date; the service validates against IST). */
export function dateIn(days) {
  const d = new Date(Date.now() + days * 86400000);
  return d.toISOString().slice(0, 10);
}

/** RFC 4122 v4-shaped id for Idempotency-Key. Math.random is fine: keys only need to be unique. */
export function uuid() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

/**
 * Load shapes. All but smoke use arrival-rate executors (an open model): k6 starts iterations on a
 * schedule whether or not earlier ones finished, so a slow server shows up as latency and dropped
 * iterations instead of silently lowering the offered load (coordinated omission).
 *   SCENARIO=smoke|ramp|spike|soak, RATE = target iterations/s, SOAK_DURATION (default 10m),
 *   PRE_VUS / MAX_VUS = VU pool for the arrival-rate executors.
 */
export function scenarios(defaultRate) {
  const kind = __ENV.SCENARIO || 'smoke';
  const rate = Number(__ENV.RATE || defaultRate);
  const preAllocatedVUs = Number(__ENV.PRE_VUS || 20);
  const maxVUs = Number(__ENV.MAX_VUS || 300);
  const arrival = { timeUnit: '1s', preAllocatedVUs, maxVUs };
  switch (kind) {
    case 'smoke':
      return { smoke: { executor: 'shared-iterations', vus: 1, iterations: Number(__ENV.ITERATIONS || 5), maxDuration: '2m' } };
    case 'ramp':
      return { ramp: { executor: 'ramping-arrival-rate', startRate: 1, ...arrival,
        stages: [{ target: rate, duration: '1m' }, { target: rate, duration: '2m' }, { target: 0, duration: '20s' }] } };
    case 'spike':
      return { spike: { executor: 'ramping-arrival-rate', startRate: Math.max(1, Math.round(rate / 4)), ...arrival,
        stages: [
          { target: Math.max(1, Math.round(rate / 4)), duration: '30s' },
          { target: rate * 2, duration: '5s' }, { target: rate * 2, duration: '30s' },
          { target: Math.max(1, Math.round(rate / 4)), duration: '5s' }, { target: Math.max(1, Math.round(rate / 4)), duration: '30s' },
        ] } };
    case 'soak':
      return { soak: { executor: 'constant-arrival-rate', rate, duration: __ENV.SOAK_DURATION || '10m', ...arrival } };
    case 'constant':
      return { constant: { executor: 'constant-arrival-rate', rate, duration: __ENV.DURATION || '1m', ...arrival } };
    default:
      throw new Error(`unknown SCENARIO ${kind}`);
  }
}
