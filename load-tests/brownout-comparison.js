// PayMesh brownout comparison: one run per routing strategy (see run-comparison.sh).
//   Stage 1 (healthy):   60% BIN 411111 / 40% BIN 424242, 2% hard declines on every PSP.
//   Stage 2 (brownout):  PSP_A, BIN 411111 only: 55% soft declines + 1900ms latency. BIN 424242 stays healthy.
//   Stage 3 (recovery):  PSP_A healthy again; does traffic come back to PSP_A (the cheapest PSP)?
// Env: BASE_URL, PSP_URL, STRATEGY (label only; set the strategy via the admin API first), RATE (payments/s,
//      default 30), STAGE_DURATION (default 2m), RESULTS_DIR (default results).
import { sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { chaos, pay, round, seconds, uuid } from './lib.js';

const STRATEGY = __ENV.STRATEGY || 'UNKNOWN';
const RATE = parseInt(__ENV.RATE || '30', 10);
const STAGE = __ENV.STAGE_DURATION || '2m';
const STAGE_S = seconds(STAGE);
const RESULTS_DIR = __ENV.RESULTS_DIR || 'results';
const BINS = ['411111', '424242'];
const PSPS = ['PSP_A', 'PSP_B', 'PSP_C'];

const HEALTHY = { baseLatencyMs: 20, hardDeclineRate: 0.02 };
const BROWNOUT = { ...HEALTHY, binOverrides: { 411111: { softDeclineRate: 0.55, baseLatencyMs: 1900 } } };

const approved = new Rate('approved');                  // payment ended SUCCEEDED
const firstAttemptOk = new Rate('first_attempt_success'); // attempt #1 SUCCEEDED (no failover needed)
const firstPsp = {};
PSPS.forEach((p) => { firstPsp[p] = new Counter(`first_psp_${p}`); });
const payments = new Counter('payments');
const serverErrors = new Rate('server_errors');
const latency = new Trend('payment_latency', true);

// Thresholds on tagged sub-metrics make k6 keep (and report) the per-stage, per-BIN values.
const thresholds = { server_errors: ['rate==0'] };
for (const stage of ['1', '2', '3']) {
  thresholds[`payment_latency{stage:${stage}}`] = ['p(99)>=0'];
  for (const bin of BINS) {
    thresholds[`approved{stage:${stage},bin:${bin}}`] = ['rate>=0'];
    thresholds[`first_attempt_success{stage:${stage},bin:${bin}}`] = ['rate>=0'];
    for (const p of PSPS) thresholds[`first_psp_${p}{stage:${stage},bin:${bin}}`] = ['count>=0'];
  }
}

export const options = {
  discardResponseBodies: false,
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds,
  scenarios: {
    traffic: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: `${3 * STAGE_S}s`,
      preAllocatedVUs: Math.max(20, RATE * 2),
      maxVUs: Math.max(200, RATE * 10),
      exec: 'traffic',
    },
    chaos_controller: {
      executor: 'per-vu-iterations',
      vus: 1,
      iterations: 1,
      maxDuration: `${3 * STAGE_S + 30}s`,
      exec: 'controller',
    },
  },
};

export function setup() {
  PSPS.forEach((p) => chaos(p, HEALTHY));
  return { t0: Date.now() };
}

export function controller() {
  sleep(STAGE_S);
  chaos('PSP_A', BROWNOUT);
  sleep(STAGE_S);
  chaos('PSP_A', HEALTHY);
}

export function traffic(data) {
  const elapsed = (Date.now() - data.t0) / 1000;
  const stage = elapsed < STAGE_S ? '1' : elapsed < 2 * STAGE_S ? '2' : '3';
  const bin = Math.random() < 0.6 ? '411111' : '424242';
  const key = `k6-${STRATEGY}-${uuid()}`;
  const r = pay(key, bin, 'merchant-k6');
  const tags = { stage, bin };
  payments.add(1, tags);
  serverErrors.add(r.status >= 500 && r.status !== 502, tags); // 502 = every PSP failed: a business outcome
  latency.add(r.timings.duration, { stage });
  if (r.status === 0 || r.status >= 500 && r.status !== 502) return;
  const body = r.json();
  approved.add(body.status === 'SUCCEEDED', tags);
  const first = (body.attempts || []).find((a) => a.attemptNumber === 1);
  if (first) {
    firstAttemptOk.add(first.status === 'SUCCEEDED', tags);
    firstPsp[first.pspId].add(1, tags);
  }
}

function sub(data, metric, tags, field) {
  const key = `${metric}{${tags}}`;
  const m = data.metrics[key];
  return m ? m.values[field] : null;
}

export function handleSummary(data) {
  const share = (stage, bin, psp) => {
    const counts = PSPS.map((p) => sub(data, `first_psp_${p}`, `stage:${stage},bin:${bin}`, 'count') || 0);
    const total = counts.reduce((a, b) => a + b, 0);
    return total ? (sub(data, `first_psp_${psp}`, `stage:${stage},bin:${bin}`, 'count') || 0) / total : null;
  };
  const totalPayments = data.metrics.payments ? data.metrics.payments.values.count : 0;
  const result = {
    strategy: STRATEGY,
    rateTarget: RATE,
    stageSeconds: STAGE_S,
    payments: totalPayments,
    tps: round(totalPayments / (3 * STAGE_S), 2),
    serverErrorRate: data.metrics.server_errors ? data.metrics.server_errors.values.rate : null,
    latencyMs: {
      p95: round(data.metrics.payment_latency.values['p(95)'], 1),
      p99: round(data.metrics.payment_latency.values['p(99)'], 1),
    },
    stages: {},
  };
  for (const stage of ['1', '2', '3']) {
    result.stages[stage] = {
      latencyP95Ms: round(sub(data, 'payment_latency', `stage:${stage}`, 'p(95)'), 1),
      latencyP99Ms: round(sub(data, 'payment_latency', `stage:${stage}`, 'p(99)'), 1),
    };
    for (const bin of BINS) {
      result.stages[stage][bin] = {
        approvalRate: round(sub(data, 'approved', `stage:${stage},bin:${bin}`, 'rate')),
        firstAttemptSuccess: round(sub(data, 'first_attempt_success', `stage:${stage},bin:${bin}`, 'rate')),
        firstPspShare: Object.fromEntries(PSPS.map((p) => [p, round(share(stage, bin, p))])),
      };
    }
  }
  const s2 = result.stages['2']['411111'];
  const s3 = result.stages['3']['411111'];
  const text = [
    `strategy=${STRATEGY} payments=${totalPayments} tps=${result.tps} p95=${result.latencyMs.p95}ms p99=${result.latencyMs.p99}ms`,
    `stage 2 BIN 411111: approval=${s2.approvalRate} first-attempt=${s2.firstAttemptSuccess} share=${JSON.stringify(s2.firstPspShare)}`,
    `stage 3 BIN 411111: PSP_A share=${s3.firstPspShare.PSP_A}`,
    '',
  ].join('\n');
  return {
    stdout: text,
    [`${RESULTS_DIR}/brownout-${STRATEGY}.json`]: JSON.stringify(result, null, 2),
  };
}
