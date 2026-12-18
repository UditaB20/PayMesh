// Shared helpers for the PayMesh k6 suite (grafana/k6:2.4.0).
import http from 'k6/http';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const PSP_URL = __ENV.PSP_URL || 'http://localhost:8081';
export const JSON_HEADERS = { 'Content-Type': 'application/json' };

/** "90s", "2m", "1m30s", "500ms" -> seconds. */
export function seconds(d) {
  let total = 0;
  const re = /(\d+(?:\.\d+)?)(ms|s|m|h)/g;
  let m;
  while ((m = re.exec(d)) !== null) {
    const v = parseFloat(m[1]);
    total += m[2] === 'ms' ? v / 1000 : m[2] === 's' ? v : m[2] === 'm' ? v * 60 : v * 3600;
  }
  if (total === 0) throw new Error(`cannot parse duration "${d}"`);
  return total;
}

export function uuid() {
  // RFC 4122 v4 from Math.random: fine for idempotency keys in a load test.
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

export function pay(idempotencyKey, cardBin, merchantId, amountMinor = 1000) {
  return http.post(`${BASE_URL}/v1/payments`,
    JSON.stringify({ amountMinor, currency: 'INR', cardBin, cardToken: `tok_${idempotencyKey}` }),
    {
      headers: { ...JSON_HEADERS, 'Idempotency-Key': idempotencyKey, 'X-Merchant-Id': merchantId },
      tags: { name: 'POST /v1/payments' },
      timeout: '30s',
    });
}

export function chaos(psp, profile) {
  const r = http.put(`${PSP_URL}/chaos/${psp}`, JSON.stringify(profile),
    { headers: JSON_HEADERS, tags: { name: 'chaos' } });
  if (r.status !== 200) throw new Error(`PUT /chaos/${psp} -> ${r.status} ${r.body}`);
}

export function pspStats(psp) {
  return http.get(`${PSP_URL}/chaos/${psp}/stats`, { tags: { name: 'chaos' } }).json();
}

export function round(v, digits = 4) {
  return v === undefined || v === null || Number.isNaN(v) ? null : Math.round(v * 10 ** digits) / 10 ** digits;
}
