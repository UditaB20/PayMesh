import { useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Flame, Play, RotateCcw, Square, Zap } from 'lucide-react';
import {
  createPayment,
  getChaosStats,
  resetAllChaos,
  setChaosProfile,
} from '../../api/client';
import { PSP_IDS, type ChaosProfile, type PspId } from '../../types/api';
import { generateIdempotencyKey } from '../../utils/money';

interface BurstMetrics {
  sent: number;
  succeeded: number;
  declined: number;
  failed: number;
  pending: number;
  firstAttemptPspByBin: Record<string, Record<string, number>>;
}

const EMPTY_BURST: BurstMetrics = {
  sent: 0,
  succeeded: 0,
  declined: 0,
  failed: 0,
  pending: 0,
  firstAttemptPspByBin: { '411111': {}, '424242': {} },
};

export function ChaosLabView() {
  const qc = useQueryClient();
  const [selectedPsp, setSelectedPsp] = useState<PspId>('PSP_A');
  const [baseLatencyMs, setBaseLatencyMs] = useState(20);
  const [softDeclineRate, setSoftDeclineRate] = useState(0);
  const [hardDeclineRate, setHardDeclineRate] = useState(0);
  const [timeoutDropRate, setTimeoutDropRate] = useState(0);
  const [unavailableRate, setUnavailableRate] = useState(0);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  // Mini traffic generator state
  const [burstCount, setBurstCount] = useState(60);
  const [burstTps, setBurstTps] = useState(5);
  const [runningBurst, setRunningBurst] = useState(false);
  const [burstMetrics, setBurstMetrics] = useState<BurstMetrics>(EMPTY_BURST);
  const abortRef = useRef<AbortController | null>(null);

  const statsQuery = useQuery({
    queryKey: ['chaos-stats'],
    queryFn: getChaosStats,
    refetchInterval: 2000,
    refetchIntervalInBackground: false,
  });

  const applyChaosMutation = useMutation({
    mutationFn: ({ pspId, profile }: { pspId: PspId; profile: ChaosProfile }) =>
      setChaosProfile(pspId, profile),
    onSuccess: (_, vars) => {
      setStatusMessage(`Applied chaos profile to ${vars.pspId}.`);
      qc.invalidateQueries({ queryKey: ['chaos-stats'] });
    },
    onError: (err) => {
      setStatusMessage(err instanceof Error ? err.message : 'Failed to apply chaos profile');
    },
  });

  const resetMutation = useMutation({
    mutationFn: resetAllChaos,
    onSuccess: () => {
      setStatusMessage('Reset all PSPs to healthy profile and cleared simulator charges.');
      qc.invalidateQueries({ queryKey: ['chaos-stats'] });
    },
  });

  async function runScenario(name: string, pspId: PspId, profile: ChaosProfile) {
    await applyChaosMutation.mutateAsync({ pspId, profile });
    setStatusMessage(`Scenario active: ${name}`);
  }

  async function startBurst() {
    if (runningBurst) return;
    const controller = new AbortController();
    abortRef.current = controller;
    setRunningBurst(true);
    setBurstMetrics(EMPTY_BURST);

    const intervalMs = Math.max(100, Math.round(1000 / Math.min(10, Math.max(1, burstTps))));

    for (let i = 0; i < burstCount; i++) {
      if (controller.signal.aborted) break;
      const bin = i % 5 < 3 ? '411111' : '424242'; // 60% 411111 / 40% 424242
      const key = generateIdempotencyKey('burst');

      createPayment(
        { amountMinor: 49900, currency: 'INR', cardBin: bin, cardToken: 'tok_burst' },
        { idempotencyKey: key, merchantId: 'm1' },
        controller.signal,
      )
        .then((res) => {
          setBurstMetrics((prev) => {
            const next: BurstMetrics = {
              ...prev,
              sent: prev.sent + 1,
              succeeded: prev.succeeded + (res.payment?.status === 'SUCCEEDED' ? 1 : 0),
              declined: prev.declined + (res.payment?.status === 'DECLINED' ? 1 : 0),
              failed: prev.failed + (res.payment?.status === 'FAILED' ? 1 : 0),
              pending:
                prev.pending +
                (res.payment?.status === 'PENDING_RECONCILIATION' ||
                res.payment?.status === 'PROCESSING'
                  ? 1
                  : 0),
              firstAttemptPspByBin: {
                '411111': { ...prev.firstAttemptPspByBin['411111'] },
                '424242': { ...prev.firstAttemptPspByBin['424242'] },
              },
            };
            const firstPsp = res.payment?.attempts?.[0]?.pspId;
            if (firstPsp) {
              const bucket = next.firstAttemptPspByBin[bin] ?? {};
              bucket[firstPsp] = (bucket[firstPsp] ?? 0) + 1;
              next.firstAttemptPspByBin[bin] = bucket;
            }
            return next;
          });
        })
        .catch(() => {
          // aborted or network error
        });

      await new Promise((r) => setTimeout(r, intervalMs));
    }

    setRunningBurst(false);
    qc.invalidateQueries({ queryKey: ['chaos-stats'] });
    qc.invalidateQueries({ queryKey: ['bandit-state'] });
  }

  function stopBurst() {
    abortRef.current?.abort();
    setRunningBurst(false);
  }

  return (
    <div className="space-y-6">
      {/* 1-Click Scenario Presets */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
              1-Click Chaos Scenarios (PUT /chaos/:psp)
            </h2>
            <p className="mt-0.5 text-xs text-slate-400">
              Reproduce the exact fault profiles from the PayMesh report in one click.
            </p>
          </div>
          <button
            type="button"
            disabled={resetMutation.isPending}
            onClick={() => resetMutation.mutate()}
            className="inline-flex items-center gap-1.5 rounded-lg border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs font-medium text-emerald-300 hover:bg-emerald-500/20"
          >
            <RotateCcw className="h-3.5 w-3.5" /> Reset All Healthy
          </button>
        </div>

        <div className="mt-4 grid grid-cols-1 gap-3 md:grid-cols-3">
          <button
            type="button"
            onClick={() =>
              runScenario('BIN 411111 Brownout on PSP_A', 'PSP_A', {
                baseLatencyMs: 20,
                binOverrides: {
                  '411111': { softDeclineRate: 0.55, baseLatencyMs: 1900 },
                },
              })
            }
            className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-4 text-left hover:bg-amber-500/20"
          >
            <div className="flex items-center gap-2 text-sm font-semibold text-amber-200">
              <Flame className="h-4 w-4" /> BIN 411111 Brownout (PSP_A)
            </div>
            <p className="mt-1 text-xs text-amber-200/75">
              55% soft declines + 1900ms latency for BIN 411111 only; BIN 424242 stays healthy.
            </p>
          </button>

          <button
            type="button"
            onClick={() =>
              runScenario('PSP_A Hard Outage (503)', 'PSP_A', {
                unavailableRate: 1.0,
              })
            }
            className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-4 text-left hover:bg-rose-500/20"
          >
            <div className="flex items-center gap-2 text-sm font-semibold text-rose-200">
              <Zap className="h-4 w-4" /> PSP_A Full Outage (503)
            </div>
            <p className="mt-1 text-xs text-rose-200/75">
              100% HTTP 503 on PSP_A to trigger failover and trip the Resilience4j breaker OPEN.
            </p>
          </button>

          <button
            type="button"
            onClick={() =>
              runScenario('Ambiguous Timeout + Stalled Inquiry (PSP_A)', 'PSP_A', {
                timeoutDropRate: 1.0,
                statusInquiryFailureRate: 1.0,
              })
            }
            className="rounded-xl border border-sky-500/30 bg-sky-500/10 p-4 text-left hover:bg-sky-500/20"
          >
            <div className="flex items-center gap-2 text-sm font-semibold text-sky-200">
              <Zap className="h-4 w-4" /> Ambiguous Timeout → 202 Parked
            </div>
            <p className="mt-1 text-xs text-sky-200/75">
              PSP_A captures then drops response &amp; stalls inquiry, parking the payment safely.
            </p>
          </button>
        </div>

        {statusMessage && (
          <p className="mt-3 rounded-lg bg-slate-950 px-3 py-2 font-mono text-xs text-indigo-300">
            {statusMessage}
          </p>
        )}
      </section>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
        {/* Custom Chaos Form */}
        <section className="rounded-xl border border-slate-800 bg-slate-900/70 p-5 lg:col-span-5">
          <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
            Custom Fault Profile
          </h2>
          <div className="mt-4 space-y-3 text-xs">
            <div className="flex gap-2">
              {PSP_IDS.map((psp) => (
                <button
                  key={psp}
                  type="button"
                  onClick={() => setSelectedPsp(psp)}
                  className={`flex-1 rounded-lg border py-2 font-mono font-medium ${
                    selectedPsp === psp
                      ? 'border-indigo-500 bg-indigo-500/20 text-indigo-200'
                      : 'border-slate-700 bg-slate-950 text-slate-400'
                  }`}
                >
                  {psp}
                </button>
              ))}
            </div>

            <label className="block text-slate-400">
              Base Latency (ms): <span className="font-mono text-white">{baseLatencyMs}</span>
              <input
                type="range"
                min={0}
                max={2500}
                step={50}
                value={baseLatencyMs}
                onChange={(e) => setBaseLatencyMs(Number(e.target.value))}
                className="mt-1 w-full accent-indigo-500"
              />
            </label>

            <label className="block text-slate-400">
              Soft Decline Rate: <span className="font-mono text-white">{Math.round(softDeclineRate * 100)}%</span>
              <input
                type="range"
                min={0}
                max={1}
                step={0.05}
                value={softDeclineRate}
                onChange={(e) => setSoftDeclineRate(Number(e.target.value))}
                className="mt-1 w-full accent-indigo-500"
              />
            </label>

            <label className="block text-slate-400">
              Hard Decline Rate: <span className="font-mono text-white">{Math.round(hardDeclineRate * 100)}%</span>
              <input
                type="range"
                min={0}
                max={1}
                step={0.05}
                value={hardDeclineRate}
                onChange={(e) => setHardDeclineRate(Number(e.target.value))}
                className="mt-1 w-full accent-indigo-500"
              />
            </label>

            <label className="block text-slate-400">
              Timeout Drop Rate: <span className="font-mono text-white">{Math.round(timeoutDropRate * 100)}%</span>
              <input
                type="range"
                min={0}
                max={1}
                step={0.05}
                value={timeoutDropRate}
                onChange={(e) => setTimeoutDropRate(Number(e.target.value))}
                className="mt-1 w-full accent-indigo-500"
              />
            </label>

            <label className="block text-slate-400">
              503 Unavailable Rate: <span className="font-mono text-white">{Math.round(unavailableRate * 100)}%</span>
              <input
                type="range"
                min={0}
                max={1}
                step={0.05}
                value={unavailableRate}
                onChange={(e) => setUnavailableRate(Number(e.target.value))}
                className="mt-1 w-full accent-indigo-500"
              />
            </label>

            <button
              type="button"
              disabled={applyChaosMutation.isPending}
              onClick={() =>
                applyChaosMutation.mutate({
                  pspId: selectedPsp,
                  profile: {
                    baseLatencyMs,
                    softDeclineRate,
                    hardDeclineRate,
                    timeoutDropRate,
                    unavailableRate,
                  },
                })
              }
              className="w-full rounded-lg bg-indigo-600 py-2.5 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
            >
              Apply to {selectedPsp}
            </button>
          </div>
        </section>

        {/* Mini Traffic Generator + Live Simulator Stats */}
        <section className="space-y-4 lg:col-span-7">
          <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div>
                <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
                  In-Browser Traffic Runner (60% BIN 411111 / 40% BIN 424242)
                </h2>
                <p className="mt-0.5 text-xs text-slate-400">
                  Capped at 10 TPS for browser safety; use k6 for 100–250 TPS benchmarks.
                </p>
              </div>
              {runningBurst ? (
                <button
                  type="button"
                  onClick={stopBurst}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-rose-600 px-3 py-2 text-xs font-medium text-white hover:bg-rose-500"
                >
                  <Square className="h-3.5 w-3.5" /> Stop
                </button>
              ) : (
                <button
                  type="button"
                  onClick={startBurst}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-emerald-600 px-3 py-2 text-xs font-medium text-white hover:bg-emerald-500"
                >
                  <Play className="h-3.5 w-3.5" /> Run Burst
                </button>
              )}
            </div>

            <div className="mt-3 grid grid-cols-2 gap-3 text-xs">
              <label className="text-slate-400">
                Total Payments
                <input
                  type="number"
                  min={5}
                  max={200}
                  value={burstCount}
                  onChange={(e) => setBurstCount(Number(e.target.value))}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-1.5 font-mono text-white"
                />
              </label>
              <label className="text-slate-400">
                Rate (1–10 TPS)
                <input
                  type="number"
                  min={1}
                  max={10}
                  value={burstTps}
                  onChange={(e) => setBurstTps(Number(e.target.value))}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-1.5 font-mono text-white"
                />
              </label>
            </div>

            <div className="mt-4 grid grid-cols-5 gap-2 text-center font-mono text-xs">
              <div className="rounded-lg bg-slate-950 p-2">
                <div className="text-slate-500">Done</div>
                <div className="text-white">{burstMetrics.sent}</div>
              </div>
              <div className="rounded-lg bg-slate-950 p-2">
                <div className="text-slate-500">OK</div>
                <div className="text-emerald-300">{burstMetrics.succeeded}</div>
              </div>
              <div className="rounded-lg bg-slate-950 p-2">
                <div className="text-slate-500">Declined</div>
                <div className="text-amber-300">{burstMetrics.declined}</div>
              </div>
              <div className="rounded-lg bg-slate-950 p-2">
                <div className="text-slate-500">Parked</div>
                <div className="text-sky-300">{burstMetrics.pending}</div>
              </div>
              <div className="rounded-lg bg-slate-950 p-2">
                <div className="text-slate-500">Failed</div>
                <div className="text-rose-300">{burstMetrics.failed}</div>
              </div>
            </div>

            <div className="mt-4 grid grid-cols-2 gap-3 text-xs">
              {(['411111', '424242'] as const).map((bin) => {
                const counts = burstMetrics.firstAttemptPspByBin[bin] ?? {};
                const total = Object.values(counts).reduce((a, b) => a + b, 0);
                return (
                  <div key={bin} className="rounded-lg bg-slate-950 p-3">
                    <div className="font-mono font-semibold text-slate-300">
                      First-Attempt Share · BIN {bin} ({total})
                    </div>
                    <div className="mt-2 space-y-1.5 font-mono">
                      {PSP_IDS.map((psp) => {
                        const c = counts[psp] ?? 0;
                        const pct = total > 0 ? Math.round((c / total) * 100) : 0;
                        return (
                          <div key={psp} className="flex items-center gap-2">
                            <span className="w-12 text-slate-400">{psp}</span>
                            <div className="h-2 flex-1 overflow-hidden rounded-full bg-slate-800">
                              <div className="h-full bg-indigo-500" style={{ width: `${pct}%` }} />
                            </div>
                            <span className="w-10 text-right text-slate-300">{pct}%</span>
                          </div>
                        );
                      })}
                    </div>
                  </div>
                );
              })}
            </div>
          </div>

          {/* Live Simulator Counters */}
          <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
            <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
              PSP Simulator Ground Truth (GET /chaos/stats)
            </h2>
            <div className="mt-3 overflow-x-auto">
              <table className="w-full text-left font-mono text-xs">
                <thead className="border-b border-slate-800 text-slate-400">
                  <tr>
                    <th className="py-2 pr-2">PSP</th>
                    <th className="py-2 pr-2 text-right">Auth</th>
                    <th className="py-2 pr-2 text-right">Inquiries</th>
                    <th className="py-2 pr-2 text-right">Captures</th>
                    <th className="py-2 pr-2 text-right">Declined</th>
                    <th className="py-2 text-right">Refunds</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800/70">
                  {(statsQuery.data ?? []).map((row) => (
                    <tr key={row.pspId}>
                      <td className="py-2 pr-2 font-semibold text-white">{row.pspId}</td>
                      <td className="py-2 pr-2 text-right text-slate-300">{row.authorizeRequests}</td>
                      <td className="py-2 pr-2 text-right text-sky-300">{row.statusInquiries}</td>
                      <td className="py-2 pr-2 text-right text-emerald-300">{row.captures}</td>
                      <td className="py-2 pr-2 text-right text-amber-300">{row.declined}</td>
                      <td className="py-2 text-right text-purple-300">{row.refunds}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </section>
      </div>
    </div>
  );
}
