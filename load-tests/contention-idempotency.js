// PayMesh contention + idempotency + sustained throughput.
//   race    (0-5s):    50 VUs fire the same 5 fresh Idempotency-Keys at once (10 concurrent requests per key).
//   replay  (5-25s):   50 VUs keep replaying those 5 keys; every response must carry the key's paymentId.
//   verify  (26s):     the PSP simulator must have seen exactly 5 authorize calls for all of the above.
//   steady  (30s-):    constant arrival RATE payments/s with unique keys for DURATION; measures sustained
//                      TPS and p95/p99, and requires zero 5xx.
// Env: BASE_URL, PSP_URL, RATE (default 100), DURATION (default 2m), RESULTS_DIR (default results).
import exec from 'k6/execution';
import { check } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { chaos, pay, pspStats, round, seconds, uuid } from './lib.js';

const RATE = parseInt(__ENV.RATE || '100', 10);
const DURATION = __ENV.DURATION || '2m';
const DURATION_S = seconds(DURATION);
const RESULTS_DIR = __ENV.RESULTS_DIR || 'results';
const HOT_KEYS = 5;
const PSPS = ['PSP_A', 'PSP_B', 'PSP_C'];

const sameId = new Rate('idempotent_same_payment');
const oneCharge = new Rate('exactly_one_authorize_per_key');
const serverErrors = new Rate('server_errors');
const steadyPayments = new Counter('steady_payments');
const steadyLatency = new Trend('steady_latency', true);

export const options = {
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    server_errors: ['rate==0'],
    idempotent_same_payment: ['rate==1'],
    exactly_one_authorize_per_key: ['rate==1'],
  },
  scenarios: {
    race: { executor: 'per-vu-iterations', vus: 50, iterations: 1, maxDuration: '5s', exec: 'race' },
    replay: { executor: 'constant-vus', vus: 50, duration: '20s', startTime: '5s', exec: 'replay' },
    verify: { executor: 'per-vu-iterations', vus: 1, iterations: 1, startTime: '26s', exec: 'verify' },
    steady: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION, startTime: '30s',
      preAllocatedVUs: Math.max(50, RATE), maxVUs: Math.max(300, RATE * 5), exec: 'steady',
    },
  },
};

export function setup() {
  PSPS.forEach((p) => chaos(p, { baseLatencyMs: 20 }));
  const run = uuid().slice(0, 8);
  const keys = Array.from({ length: HOT_KEYS }, (_, i) => `hot-${run}-${i}`);
  const before = PSPS.reduce((n, p) => n + pspStats(p).authorizeRequests, 0);
  return { keys, before };
}

function hot(data) {
  const key = data.keys[exec.vu.idInTest % HOT_KEYS];
  const r = pay(key, '424242', 'merchant-k6-hot', 4242);
  serverErrors.add(r.status >= 500);
  return { key, r };
}

const seen = {}; // per VU: key -> paymentId

export function race(data) {
  const { key, r } = hot(data);
  if (r.status === 200) seen[key] = r.json('paymentId');
}

export function replay(data) {
  const { key, r } = hot(data);
  if (r.status !== 200) {
    sameId.add(false);
    return;
  }
  const id = r.json('paymentId');
  if (!seen[key]) seen[key] = id;
  sameId.add(id === seen[key]);
}

export function verify(data) {
  const after = PSPS.reduce((n, p) => n + pspStats(p).authorizeRequests, 0);
  const calls = after - data.before;
  oneCharge.add(calls === HOT_KEYS);
  check(calls, { [`PSP authorize calls for ${HOT_KEYS} hot keys == ${HOT_KEYS}`]: (c) => c === HOT_KEYS });
  console.log(`hot keys: ${HOT_KEYS}, PSP authorize calls: ${calls}`);
}

export function steady() {
  const r = pay(`k6-steady-${uuid()}`, Math.random() < 0.6 ? '411111' : '424242', 'merchant-k6');
  serverErrors.add(r.status >= 500);
  steadyPayments.add(1);
  steadyLatency.add(r.timings.duration);
}

export function handleSummary(data) {
  const m = data.metrics;
  const count = m.steady_payments ? m.steady_payments.values.count : 0;
  const result = {
    targetRate: RATE,
    steadySeconds: DURATION_S,
    steadyPayments: count,
    sustainedTps: round(count / DURATION_S, 2),
    steadyLatencyMs: m.steady_latency ? {
      p50: round(m.steady_latency.values.med, 1),
      p95: round(m.steady_latency.values['p(95)'], 1),
      p99: round(m.steady_latency.values['p(99)'], 1),
    } : null,
    serverErrorRate: m.server_errors ? m.server_errors.values.rate : null,
    idempotentSamePaymentRate: m.idempotent_same_payment ? m.idempotent_same_payment.values.rate : null,
    idempotentChecks: m.idempotent_same_payment ? m.idempotent_same_payment.values.passes + m.idempotent_same_payment.values.fails : 0,
    exactlyOneAuthorizePerKey: m.exactly_one_authorize_per_key ? m.exactly_one_authorize_per_key.values.rate === 1 : null,
  };
  const text = `steady: ${count} payments in ${DURATION_S}s = ${result.sustainedTps} TPS, `
    + `p95=${result.steadyLatencyMs && result.steadyLatencyMs.p95}ms p99=${result.steadyLatencyMs && result.steadyLatencyMs.p99}ms, `
    + `5xx rate=${result.serverErrorRate}; idempotency: ${result.idempotentChecks} replays, same-payment rate=`
    + `${result.idempotentSamePaymentRate}, one authorize per key=${result.exactlyOneAuthorizePerKey}\n`;
  return { stdout: text, [`${RESULTS_DIR}/contention.json`]: JSON.stringify(result, null, 2) };
}
