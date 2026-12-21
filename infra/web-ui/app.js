// PayMesh demo console. Plain browser JavaScript, no build step.
// nginx proxies /api/* to the orchestrator and /sim/* to the PSP simulator (see nginx.conf).
'use strict';

const API = '/api';
const SIM = '/sim';
const PSPS = ['PSP_A', 'PSP_B', 'PSP_C'];
const STRATEGY_HELP = {
  STATIC: 'Fixed priority order, no learning (baseline).',
  VANILLA_TS: 'Thompson Sampling per PSP, no context and no decay.',
  DISCOUNTED_CTX_TS: 'Discounted contextual Thompson Sampling per BIN and currency, with a global fallback.',
};

const HEALTHY = { baseLatencyMs: 20 };
const PRESETS = {
  healthy: HEALTHY,
  brownout: { baseLatencyMs: 20, hardDeclineRate: 0.02,
    binOverrides: { 411111: { softDeclineRate: 0.55, baseLatencyMs: 1900 } } },
  slow: { baseLatencyMs: 1500, p99LatencyMs: 3000 },
  flaky: { baseLatencyMs: 20, unavailableRate: 0.4 },
  outage: { baseLatencyMs: 20, unavailableRate: 1.0 },
  timeouts: { baseLatencyMs: 20, timeoutDropRate: 0.3, dropDelayMs: 5000 },
  webhooks: { baseLatencyMs: 20, duplicateWebhookRate: 0.5, outOfOrderWebhookRate: 0.5, webhookDelayMs: 200 },
};

const $ = (id) => document.getElementById(id);

const state = {
  chaosPsp: 'PSP_A',
  recent: [],
  burst: null,
};

// ---------- helpers ----------

function esc(v) {
  return String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

function newKey() {
  if (window.crypto && crypto.randomUUID) return 'ui-' + crypto.randomUUID();
  // crypto.randomUUID needs a secure context (localhost or https); fall back elsewhere.
  return 'ui-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 12);
}

let toastTimer;
function toast(msg, isError = false) {
  const t = $('toast');
  t.textContent = msg;
  t.className = 'show' + (isError ? ' error' : '');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.className = ''; }, isError ? 6000 : 2500);
}

async function call(method, url, body, headers = {}) {
  const opts = { method, headers: { ...headers } };
  if (body !== undefined) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = typeof body === 'string' ? body : JSON.stringify(body);
  }
  const res = await fetch(url, opts);
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  return { ok: res.ok, status: res.status, data };
}

function errText(r) {
  if (r.data && typeof r.data === 'object') return r.data.message || r.data.error || JSON.stringify(r.data);
  if (r.status === 502 || r.status === 504) return 'service unreachable (is it still starting?)';
  return r.data || `HTTP ${r.status}`;
}

function statusClass(status) {
  switch (status) {
    case 'SUCCEEDED': case 'CAPTURED': case 'CLOSED': return 'ok';
    case 'PROCESSING': case 'PENDING_RECONCILIATION': case 'HALF_OPEN': case 'AUTHORIZED': return 'warn';
    case 'DECLINED': case 'FAILED': case 'OPEN': case 'FORCED_OPEN': return 'bad';
    default: return '';
  }
}

function badge(text) {
  return `<span class="badge ${statusClass(text)}">${esc(text)}</span>`;
}

function fmtNum(v, digits = 2) {
  const n = Number(v);
  return Number.isFinite(n) ? n.toFixed(digits) : '-';
}

function fmtPct(v) {
  const n = Number(v);
  return Number.isFinite(n) && n >= 0 ? n.toFixed(1) + '%' : '-';
}

function fmtTime(ms) {
  const n = Number(ms);
  if (!Number.isFinite(n) || n <= 0) return '-';
  const ago = Math.round((Date.now() - n) / 1000);
  return ago < 60 ? `${ago}s ago` : ago < 3600 ? `${Math.round(ago / 60)}m ago` : new Date(n).toLocaleTimeString();
}

// ---------- checkout ----------

function paymentRequest(bin) {
  const amount = Number($('amount').value);
  return {
    body: {
      amountMinor: Math.round(amount * 100),
      currency: $('currency').value.trim().toUpperCase(),
      cardBin: bin ?? $('bin').value.trim(),
      cardToken: $('token').value.trim(),
    },
    merchant: $('merchant').value.trim(),
  };
}

async function pay(key, req) {
  const started = performance.now();
  const r = await call('POST', `${API}/v1/payments`, req.body,
    { 'Idempotency-Key': key, 'X-Merchant-Id': req.merchant });
  return { ...r, key, req, ms: Math.round(performance.now() - started) };
}

function renderResult(r) {
  const d = r.data && typeof r.data === 'object' ? r.data : null;
  let html = `<div class="result-head"><span class="code">HTTP ${r.status}</span>`;
  if (d && d.status) html += badge(d.status);
  html += `<span class="muted">${r.ms} ms</span>`;
  if (d && d.routingStrategy) html += `<span class="muted">via ${esc(d.routingStrategy)}</span>`;
  html += '</div>';
  if (d && d.paymentId) {
    html += `<p class="mono">payment ${esc(d.paymentId)}<br>key ${esc(r.key)}</p>`;
  } else if (r.status === 409) {
    html += '<p>This Idempotency-Key was already used with a different payload.</p>';
  } else if (!r.ok) {
    html += `<p>${esc(errText(r))}</p>`;
  }
  if (d && Array.isArray(d.attempts) && d.attempts.length) {
    html += '<div class="tbl-wrap"><table class="tbl"><thead><tr><th>#</th><th>PSP</th><th>Status</th><th>Outcome</th>'
      + '<th>Decline</th><th>Latency</th><th>PSP txn</th></tr></thead><tbody>';
    for (const a of d.attempts) {
      html += `<tr><td>${a.attemptNumber}</td><td>${esc(a.pspId)}</td><td>${badge(a.status)}</td>`
        + `<td>${esc(a.outcomeCategory ?? '-')}</td><td>${esc(a.declineCode ?? '-')}</td>`
        + `<td class="num">${a.latencyMs != null ? a.latencyMs + ' ms' : '-'}</td>`
        + `<td class="mono">${esc(a.pspTransactionId ?? '-')}</td></tr>`;
    }
    html += '</tbody></table></div>';
  }
  if (d && d.paymentId && (d.status === 'PROCESSING' || d.status === 'PENDING_RECONCILIATION')) {
    html += `<div class="actions"><button class="ghost small" type="button" data-poll="${esc(d.paymentId)}">`
      + 'Check status again</button><span class="muted small-text">Webhooks or reconciliation settle it later.</span></div>';
  }
  html += `<details><summary>Raw response</summary><pre>${esc(JSON.stringify(r.data, null, 2))}</pre></details>`;
  $('result').innerHTML = html;
  $('result').classList.remove('muted');
}

function addRecent(r) {
  const d = r.data && typeof r.data === 'object' ? r.data : {};
  state.recent.unshift({
    time: new Date().toLocaleTimeString(),
    http: r.status,
    status: d.status ?? (r.status === 409 ? 'KEY_CONFLICT' : 'ERROR'),
    bin: r.req.body.cardBin,
    strategy: d.routingStrategy ?? '-',
    attempts: (d.attempts ?? []).map((a) => a.pspId).join(' → ') || '-',
    key: r.key,
    result: r,
  });
  state.recent.length = Math.min(state.recent.length, 25);
  renderRecent();
}

function renderRecent() {
  if (!state.recent.length) return;
  $('recent').innerHTML = state.recent.map((p, i) =>
    `<tr class="clickable" data-recent="${i}"><td>${esc(p.time)}</td><td>${p.http}</td><td>${badge(p.status)}</td>`
    + `<td>${esc(p.bin)}</td><td>${esc(p.strategy)}</td><td>${esc(p.attempts)}</td>`
    + `<td class="mono" title="${esc(p.key)}">${esc(p.key.slice(0, 14))}…</td></tr>`).join('');
}

async function onCheckout(e) {
  e.preventDefault();
  const btn = $('pay');
  btn.disabled = true;
  $('pay-hint').textContent = 'Processing…';
  try {
    const r = await pay($('idem').value.trim(), paymentRequest());
    renderResult(r);
    addRecent(r);
    if ($('auto-key').checked) $('idem').value = newKey();
    refreshOrchestrator();
  } catch (err) {
    toast('Payment request failed: ' + err.message, true);
  } finally {
    btn.disabled = false;
    $('pay-hint').textContent = '';
  }
}

async function pollPayment(id) {
  const r = await call('GET', `${API}/v1/payments/${encodeURIComponent(id)}`);
  if (!r.ok) return toast('Lookup failed: ' + errText(r), true);
  renderResult({ ...r, ms: 0, key: $('idem').value });
  toast(`Payment is ${r.data.status}`);
}

// ---------- burst ----------

async function startBurst() {
  const n = Math.max(1, Math.min(2000, Number($('burst-n').value) || 1));
  const c = Math.max(1, Math.min(32, Number($('burst-c').value) || 1));
  const bins = $('burst-bins').value.split(',').map((b) => b.trim()).filter((b) => /^\d{6}$/.test(b));
  if (!bins.length) return toast('Enter at least one 6-digit BIN', true);
  const b = state.burst = { stop: false, sent: 0, done: 0, byStatus: {}, byFirstPsp: {}, started: performance.now() };
  $('burst-start').disabled = true;
  $('burst-stop').disabled = false;
  const worker = async () => {
    while (!b.stop && b.sent < n) {
      b.sent++;
      const bin = bins[Math.floor(Math.random() * bins.length)];
      let status = 'ERROR';
      try {
        const r = await pay(newKey(), paymentRequest(bin));
        const d = r.data && typeof r.data === 'object' ? r.data : {};
        status = d.status ?? `HTTP_${r.status}`;
        const first = d.attempts && d.attempts[0] ? d.attempts[0].pspId : null;
        if (first) {
          b.byFirstPsp[bin] ??= {};
          b.byFirstPsp[bin][first] = (b.byFirstPsp[bin][first] ?? 0) + 1;
        }
        if (b.done % 10 === 0) addRecent(r);
      } catch { /* network error counted as ERROR */ }
      b.byStatus[status] = (b.byStatus[status] ?? 0) + 1;
      b.done++;
      renderBurst(n);
    }
  };
  await Promise.all(Array.from({ length: c }, worker));
  $('burst-start').disabled = false;
  $('burst-stop').disabled = true;
  renderBurst(n, true);
  refreshAll();
}

const PSP_COLORS = { PSP_A: '#3355d6', PSP_B: '#1f9e89', PSP_C: '#d9822b' };

function renderBurst(n, finished = false) {
  const b = state.burst;
  const secs = (performance.now() - b.started) / 1000;
  $('burst-progress').textContent = `${b.done} / ${n}${finished ? (b.stop ? ' (stopped)' : ' done') : ''}`
    + ` · ${(b.done / Math.max(secs, 0.001)).toFixed(1)} req/s`;
  let html = '<p>' + Object.entries(b.byStatus).map(([s, k]) => `${badge(s)} ${k}`).join(' &nbsp; ') + '</p>';
  for (const [bin, counts] of Object.entries(b.byFirstPsp)) {
    const total = Object.values(counts).reduce((x, y) => x + y, 0);
    html += `<div class="small-text">First PSP chosen for BIN ${esc(bin)}: `
      + PSPS.filter((p) => counts[p]).map((p) => `${p} ${Math.round(100 * counts[p] / total)}%`).join(', ') + '</div>';
    html += '<div class="bar">' + PSPS.filter((p) => counts[p])
      .map((p) => `<span style="width:${100 * counts[p] / total}%;background:${PSP_COLORS[p]}" title="${p}"></span>`)
      .join('') + '</div>';
  }
  $('burst-summary').innerHTML = html;
}

// ---------- routing ----------

async function refreshStrategy() {
  const r = await call('GET', `${API}/v1/admin/routing-strategy`);
  if (!r.ok) return false;
  const { strategy, available } = r.data;
  $('strategies').innerHTML = (available ?? Object.keys(STRATEGY_HELP)).map((s) =>
    `<button type="button" data-strategy="${esc(s)}" class="${s === strategy ? 'active' : ''}" `
    + `title="${esc(STRATEGY_HELP[s] ?? '')}">${esc(s)}</button>`).join('');
  $('strategy-meta').textContent = `${STRATEGY_HELP[strategy] ?? ''} Default at startup: ${r.data.default}.`;
  return true;
}

async function setStrategy(s) {
  const r = await call('PUT', `${API}/v1/admin/routing-strategy`, { strategy: s });
  if (!r.ok) return toast('Could not switch: ' + errText(r), true);
  toast(`Routing strategy ${r.data.previous} → ${r.data.strategy}`);
  refreshStrategy();
}

async function resetRouting() {
  if (!confirm('Delete all bandit state in Redis and close every circuit breaker?')) return;
  const r = await call('POST', `${API}/v1/admin/reset-routing-state`);
  if (!r.ok) return toast('Reset failed: ' + errText(r), true);
  toast(`Routing state reset: ${r.data.deletedKeys} bandit keys deleted, breakers closed`);
  refreshOrchestrator();
}

// ---------- breakers and bandit ----------

async function refreshBandit() {
  const r = await call('GET', `${API}/v1/admin/bandit-state`);
  if (!r.ok) {
    $('breakers').innerHTML = `<span class="muted">${esc(errText(r))}</span>`;
    return false;
  }
  renderBreakers(r.data.breakers ?? {});
  renderBandit(r.data.keys ?? {});
  return true;
}

function renderBreakers(breakers) {
  $('breakers').innerHTML = PSPS.map((p) => {
    const b = breakers[p];
    if (!b) return `<div class="breaker"><div class="name">${p}</div><span class="muted">no data</span></div>`;
    return `<div class="breaker"><div class="name">${p} ${badge(b.state)}</div><dl>`
      + `<dt>Failure rate</dt><dd>${fmtPct(b.failureRate)}</dd>`
      + `<dt>Slow-call rate</dt><dd>${fmtPct(b.slowCallRate)}</dd>`
      + `<dt>Buffered calls</dt><dd>${b.bufferedCalls}</dd>`
      + `<dt>Failed</dt><dd>${b.failedCalls}</dd>`
      + `<dt>Slow</dt><dd>${b.slowCalls}</dd></dl></div>`;
  }).join('');
}

function renderBandit(keys) {
  // Key shapes: bandit:ctx:{bin}:{currency}:{psp}, bandit:global:{psp}, bandit:vanilla:{psp}, bandit:bins:{psp}
  const rows = [];
  for (const [key, v] of Object.entries(keys)) {
    const parts = key.split(':');
    const scope = parts[1];
    if (scope === 'bins') continue;
    const psp = parts[parts.length - 1];
    const context = scope === 'ctx' ? parts.slice(2, -1).join(' / ') : '(all traffic)';
    rows.push({ scope, context, psp, ...v });
  }
  const order = { ctx: 0, global: 1, vanilla: 2 };
  rows.sort((a, b) => (order[a.scope] - order[b.scope]) || a.context.localeCompare(b.context) || a.psp.localeCompare(b.psp));
  if (!rows.length) {
    $('bandit').innerHTML = '<tr><td colspan="8" class="muted">No bandit keys yet. Send some payments with a learning strategy.</td></tr>';
    return;
  }
  $('bandit').innerHTML = rows.map((r) => {
    const mean = r.alpha / (r.alpha + r.beta);
    return `<tr><td>${esc(r.scope)}</td><td>${esc(r.context)}</td><td>${esc(r.psp)}</td>`
      + `<td class="num">${fmtNum(r.alpha)}</td><td class="num">${fmtNum(r.beta)}</td>`
      + `<td class="num">${fmtNum(mean, 3)}</td>`
      + `<td class="num">${r.ema_latency_ms != null ? fmtNum(r.ema_latency_ms, 0) + ' ms' : '-'}</td>`
      + `<td>${fmtTime(r.last_updated_epoch_ms)}</td></tr>`;
  }).join('');
}

// ---------- chaos ----------

function renderChaosTabs() {
  $('chaos-psp').innerHTML = PSPS.map((p) =>
    `<button type="button" data-chaos-psp="${p}" class="${p === state.chaosPsp ? 'active' : ''}">${p}</button>`).join('');
  $('chaos-target').textContent = state.chaosPsp;
}

async function loadChaos() {
  const r = await call('GET', `${SIM}/chaos/${state.chaosPsp}`);
  if (!r.ok) return toast('Could not read chaos profile: ' + errText(r), true);
  $('chaos-json').value = JSON.stringify(r.data, null, 2);
}

async function applyChaos(profile) {
  let body = profile;
  if (body === undefined) {
    try { body = JSON.parse($('chaos-json').value || '{}'); } catch (err) {
      return toast('Profile is not valid JSON: ' + err.message, true);
    }
  }
  const r = await call('PUT', `${SIM}/chaos/${state.chaosPsp}`, body);
  if (!r.ok) return toast('Chaos update failed: ' + errText(r), true);
  $('chaos-json').value = JSON.stringify(r.data, null, 2);
  toast(`Chaos profile applied to ${state.chaosPsp}`);
  refreshSimStats();
}

async function resetAllChaos() {
  if (!confirm('Restore every PSP to a healthy profile and forget all simulator charges?')) return;
  const r = await call('DELETE', `${SIM}/chaos`);
  if (!r.ok) return toast('Reset failed: ' + errText(r), true);
  toast('All PSPs reset to healthy');
  loadChaos();
  refreshSimStats();
}

async function refreshSimStats() {
  const r = await call('GET', `${SIM}/chaos/stats`);
  if (!r.ok) return false;
  $('sim-stats').innerHTML = r.data.map((s) =>
    `<tr><td>${esc(s.pspId)}</td><td class="num">${s.authorizeRequests}</td><td class="num">${s.captures}</td>`
    + `<td class="num">${s.declined}</td><td class="num">${s.statusInquiries}</td>`
    + `<td class="num">${s.webhooksDelivered}${s.webhooksFailed ? ` (${s.webhooksFailed} failed)` : ''}</td>`
    + `<td class="num">${s.webhooksDuplicated}</td><td class="num">${s.webhooksReordered}</td></tr>`).join('');
  return true;
}

// ---------- refresh loop ----------

function setHealth(id, up) {
  $(id).className = 'dot ' + (up ? 'up' : 'down');
}

async function refreshOrchestrator() {
  let up = false;
  try { up = (await Promise.all([refreshStrategy(), refreshBandit()])).every(Boolean); } catch { up = false; }
  setHealth('health-orch', up);
}

async function refreshSimulator() {
  let up = false;
  try { up = await refreshSimStats(); } catch { up = false; }
  setHealth('health-sim', up);
}

function refreshAll() {
  refreshOrchestrator();
  refreshSimulator();
}

// ---------- wiring ----------

document.addEventListener('click', (e) => {
  const t = e.target.closest('button, tr[data-recent]');
  if (!t) return;
  if (t.dataset.strategy) setStrategy(t.dataset.strategy);
  else if (t.dataset.chaosPsp) { state.chaosPsp = t.dataset.chaosPsp; renderChaosTabs(); loadChaos(); }
  else if (t.dataset.preset) $('chaos-json').value = JSON.stringify(PRESETS[t.dataset.preset], null, 2);
  else if (t.dataset.poll) pollPayment(t.dataset.poll);
  else if (t.dataset.recent) renderResult(state.recent[Number(t.dataset.recent)].result);
});

$('checkout').addEventListener('submit', onCheckout);
$('new-key').addEventListener('click', () => { $('idem').value = newKey(); });
$('reset-routing').addEventListener('click', resetRouting);
$('chaos-apply').addEventListener('click', () => applyChaos());
$('chaos-load').addEventListener('click', loadChaos);
$('chaos-clear').addEventListener('click', () => applyChaos(HEALTHY));
$('chaos-reset-all').addEventListener('click', resetAllChaos);
$('burst-start').addEventListener('click', startBurst);
$('burst-stop').addEventListener('click', () => { if (state.burst) state.burst.stop = true; });
$('refresh-now').addEventListener('click', refreshAll);

$('idem').value = newKey();
renderChaosTabs();
refreshAll();
loadChaos().catch(() => {});
setInterval(() => { if ($('auto-refresh').checked && !document.hidden) refreshAll(); }, 2000);
