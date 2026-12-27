import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { AlertCircle, RefreshCcw, RotateCcw } from 'lucide-react';
import {
  getBanditState,
  getRoutingStrategy,
  resetRoutingState,
  setRoutingStrategy,
} from '../../api/client';
import { PSP_FEES, PSP_IDS, type RoutingMode } from '../../types/api';

const STRATEGIES: { id: RoutingMode; label: string; desc: string }[] = [
  { id: 'STATIC', label: 'Static Priority', desc: 'Fixed PSP_A → PSP_B → PSP_C order' },
  { id: 'VANILLA_TS', label: 'Vanilla Thompson', desc: 'Global Beta posterior, no decay or BIN split' },
  {
    id: 'DISCOUNTED_CTX_TS',
    label: 'Discounted Contextual TS',
    desc: 'Per-BIN shrinkage, time decay, latency & fee utility',
  },
];

function num(val: unknown, fallback = 0): number {
  const n = typeof val === 'number' ? val : Number(val);
  return Number.isFinite(n) ? n : fallback;
}

export function RoutingConsoleView() {
  const qc = useQueryClient();

  const strategyQuery = useQuery({
    queryKey: ['routing-strategy'],
    queryFn: getRoutingStrategy,
    retry: false,
  });

  const banditQuery = useQuery({
    queryKey: ['bandit-state'],
    queryFn: getBanditState,
    refetchInterval: 2000,
    refetchIntervalInBackground: false,
    retry: false,
  });

  const switchMutation = useMutation({
    mutationFn: (mode: RoutingMode) => setRoutingStrategy(mode),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['routing-strategy'] });
      qc.invalidateQueries({ queryKey: ['bandit-state'] });
    },
  });

  const resetMutation = useMutation({
    mutationFn: resetRoutingState,
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['bandit-state'] });
    },
  });

  const currentStrategy = banditQuery.data?.strategy ?? strategyQuery.data?.strategy;
  const banditEntries = Object.entries(banditQuery.data?.keys ?? {}).sort(([a], [b]) =>
    a.localeCompare(b),
  );

  if (banditQuery.isError && strategyQuery.isError) {
    return (
      <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-6 text-sm text-amber-200">
        <div className="flex items-center gap-2 font-semibold">
          <AlertCircle className="h-5 w-5" />
          Admin Routing API Unavailable
        </div>
        <p className="mt-2 text-amber-200/80">
          Could not reach <code className="font-mono">/v1/admin/bandit-state</code>. Check that the
          orchestrator, Redis, and Redpanda services are running.
        </p>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      {/* Strategy Toggle + Reset */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
        <div className="flex flex-wrap items-center justify-between gap-4">
          <div>
            <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
              Active Routing Strategy
            </h2>
            <p className="mt-0.5 text-xs text-slate-400">
              Live switch via <code className="font-mono">PUT /v1/admin/routing-strategy</code>
            </p>
          </div>
          <button
            type="button"
            disabled={resetMutation.isPending}
            onClick={() => resetMutation.mutate()}
            className="inline-flex items-center gap-2 rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs font-medium text-rose-200 hover:bg-rose-500/20 disabled:opacity-50"
          >
            <RotateCcw className="h-3.5 w-3.5" />
            {resetMutation.isPending ? 'Resetting...' : 'Reset Bandit & Breakers'}
          </button>
        </div>

        <div className="mt-4 grid grid-cols-1 gap-3 md:grid-cols-3">
          {STRATEGIES.map((s) => {
            const active = currentStrategy === s.id;
            return (
              <button
                key={s.id}
                type="button"
                disabled={switchMutation.isPending}
                onClick={() => switchMutation.mutate(s.id)}
                className={`rounded-xl border p-4 text-left transition ${
                  active
                    ? 'border-indigo-500 bg-indigo-500/15 ring-1 ring-indigo-500/40'
                    : 'border-slate-800 bg-slate-950/70 hover:border-slate-600'
                }`}
              >
                <div className="flex items-center justify-between">
                  <span className="text-sm font-semibold text-white">{s.label}</span>
                  {active && (
                    <span className="rounded bg-indigo-500/30 px-2 py-0.5 font-mono text-[10px] text-indigo-200">
                      ACTIVE
                    </span>
                  )}
                </div>
                <p className="mt-1 text-xs text-slate-400">{s.desc}</p>
              </button>
            );
          })}
        </div>
      </section>

      {/* Resilience4j Circuit Breakers */}
      <section className="grid grid-cols-1 gap-4 md:grid-cols-3">
        {PSP_IDS.map((psp) => {
          const b = banditQuery.data?.breakers?.[psp];
          const state = b?.state ?? 'UNKNOWN';
          const ring =
            state === 'OPEN'
              ? 'border-rose-500/40'
              : state === 'HALF_OPEN'
                ? 'border-amber-500/40'
                : 'border-slate-800';
          return (
            <div key={psp} className={`rounded-xl border bg-slate-900/70 p-4 ${ring}`}>
              <div className="flex items-center justify-between">
                <div>
                  <span className="font-mono text-sm font-semibold text-white">{psp}</span>
                  <span className="ml-2 text-xs text-slate-400">Fee {PSP_FEES[psp]}</span>
                </div>
                <span className="rounded-md bg-slate-950 px-2 py-1 font-mono text-xs text-slate-200">
                  {state}
                </span>
              </div>
              <div className="mt-3 grid grid-cols-3 gap-2 text-center text-xs">
                <div className="rounded-lg bg-slate-950 p-2">
                  <div className="text-slate-500">Fail %</div>
                  <div className="mt-0.5 font-mono text-slate-200">
                    {b && b.failureRate >= 0 ? `${b.failureRate.toFixed(1)}%` : '—'}
                  </div>
                </div>
                <div className="rounded-lg bg-slate-950 p-2">
                  <div className="text-slate-500">Slow %</div>
                  <div className="mt-0.5 font-mono text-slate-200">
                    {b && b.slowCallRate >= 0 ? `${b.slowCallRate.toFixed(1)}%` : '—'}
                  </div>
                </div>
                <div className="rounded-lg bg-slate-950 p-2">
                  <div className="text-slate-500">Window</div>
                  <div className="mt-0.5 font-mono text-slate-200">{b?.bufferedCalls ?? 0}</div>
                </div>
              </div>
            </div>
          );
        })}
      </section>

      {/* Redis Bandit Posteriors */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
        <div className="flex items-center justify-between">
          <div>
            <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
              Learned Bandit Posteriors (Redis Snapshot)
            </h2>
            <p className="mt-0.5 text-xs text-slate-400">
              Polled every 2s from <code className="font-mono">GET /v1/admin/bandit-state</code>
            </p>
          </div>
          <RefreshCcw
            className={`h-4 w-4 text-slate-500 ${banditQuery.isFetching ? 'animate-spin text-indigo-400' : ''}`}
          />
        </div>

        {banditEntries.length === 0 ? (
          <p className="mt-6 text-center text-xs text-slate-500">
            No bandit keys in Redis yet. Send payments from Checkout or Chaos Lab to populate posteriors.
          </p>
        ) : (
          <div className="mt-4 overflow-x-auto">
            <table className="w-full text-left text-xs">
              <thead className="border-b border-slate-800 text-slate-400">
                <tr>
                  <th className="py-2 pr-3">Redis Key</th>
                  <th className="py-2 pr-3 text-right">Alpha (α)</th>
                  <th className="py-2 pr-3 text-right">Beta (β)</th>
                  <th className="py-2 pr-3">Expected Approval</th>
                  <th className="py-2 text-right">Latency EMA</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-800/70 font-mono">
                {banditEntries.map(([key, fields]) => {
                  const alpha = num(fields.alpha, 1);
                  const beta = num(fields.beta, 1);
                  const mean = alpha / Math.max(alpha + beta, 0.0001);
                  const lat = num(fields.ema_latency_ms ?? fields.emaLatencyMs, 0);
                  return (
                    <tr key={key} className="hover:bg-slate-800/40">
                      <td className="py-2 pr-3 text-slate-200">{key}</td>
                      <td className="py-2 pr-3 text-right text-emerald-300">{alpha.toFixed(2)}</td>
                      <td className="py-2 pr-3 text-right text-rose-300">{beta.toFixed(2)}</td>
                      <td className="py-2 pr-3">
                        <div className="flex items-center gap-2">
                          <div className="h-2 w-28 overflow-hidden rounded-full bg-slate-800">
                            <div
                              className="h-full bg-indigo-500"
                              style={{ width: `${Math.min(100, Math.max(0, mean * 100))}%` }}
                            />
                          </div>
                          <span className="text-slate-300">{(mean * 100).toFixed(1)}%</span>
                        </div>
                      </td>
                      <td className="py-2 text-right text-slate-300">
                        {lat > 0 ? `${Math.round(lat)} ms` : '—'}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
}
