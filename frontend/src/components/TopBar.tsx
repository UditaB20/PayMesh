import { Activity, ExternalLink, ShieldCheck, Sliders, Zap } from 'lucide-react';
import { useQuery } from '@tanstack/react-query';
import { getBanditState } from '../api/client';
import { PSP_IDS } from '../types/api';

export type ActiveTab = 'checkout' | 'routing' | 'chaos';

interface TopBarProps {
  activeTab: ActiveTab;
  onTabChange: (tab: ActiveTab) => void;
}

function breakerColor(state?: string): string {
  switch (state) {
    case 'CLOSED':
      return 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30';
    case 'HALF_OPEN':
      return 'bg-amber-500/15 text-amber-300 border-amber-500/30';
    case 'OPEN':
    case 'FORCED_OPEN':
      return 'bg-rose-500/15 text-rose-300 border-rose-500/30';
    default:
      return 'bg-slate-800 text-slate-400 border-slate-700';
  }
}

export function TopBar({ activeTab, onTabChange }: TopBarProps) {
  const { data: bandit } = useQuery({
    queryKey: ['bandit-state'],
    queryFn: getBanditState,
    refetchInterval: 3000,
    refetchIntervalInBackground: false,
    retry: false,
  });

  const tabs: { id: ActiveTab; label: string; icon: typeof ShieldCheck }[] = [
    { id: 'checkout', label: 'Checkout & Inspector', icon: ShieldCheck },
    { id: 'routing', label: 'Routing & Bandit', icon: Activity },
    { id: 'chaos', label: 'Chaos Lab & Traffic', icon: Zap },
  ];

  return (
    <header className="sticky top-0 z-20 border-b border-slate-800 bg-slate-950/90 backdrop-blur">
      <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-4 px-4 py-3">
        <div className="flex items-center gap-3">
          <div className="flex h-9 w-9 items-center justify-center rounded-lg bg-indigo-500/20 text-indigo-300 ring-1 ring-indigo-500/40">
            <Sliders className="h-5 w-5" />
          </div>
          <div>
            <h1 className="text-base font-semibold tracking-tight text-white">PayMesh Console</h1>
            <p className="text-xs text-slate-400">Double-Charge-Safe Adaptive Orchestrator</p>
          </div>
        </div>

        <nav className="flex items-center gap-1 rounded-lg bg-slate-900 p-1 ring-1 ring-slate-800">
          {tabs.map(({ id, label, icon: Icon }) => {
            const active = activeTab === id;
            return (
              <button
                key={id}
                type="button"
                onClick={() => onTabChange(id)}
                className={`flex items-center gap-2 rounded-md px-3 py-1.5 text-sm font-medium transition ${
                  active
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'text-slate-300 hover:bg-slate-800 hover:text-white'
                }`}
              >
                <Icon className="h-4 w-4" />
                {label}
              </button>
            );
          })}
        </nav>

        <div className="flex flex-wrap items-center gap-2 text-xs">
          {bandit && (
            <>
              <span className="rounded-md border border-indigo-500/30 bg-indigo-500/15 px-2 py-1 font-mono text-indigo-200">
                {bandit.strategy}
              </span>
              {PSP_IDS.map((psp) => {
                const st = bandit.breakers?.[psp]?.state ?? 'N/A';
                return (
                  <span
                    key={psp}
                    className={`rounded-md border px-2 py-1 font-mono ${breakerColor(st)}`}
                    title={`${psp} circuit breaker: ${st}`}
                  >
                    {psp}: {st}
                  </span>
                );
              })}
            </>
          )}
          <a
            href="http://localhost:3000"
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-1 rounded-md border border-slate-700 bg-slate-900 px-2.5 py-1 text-slate-300 hover:border-slate-500 hover:text-white"
          >
            Grafana <ExternalLink className="h-3 w-3" />
          </a>
          <a
            href="http://localhost:16686"
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-1 rounded-md border border-slate-700 bg-slate-900 px-2.5 py-1 text-slate-300 hover:border-slate-500 hover:text-white"
          >
            Jaeger <ExternalLink className="h-3 w-3" />
          </a>
        </div>
      </div>
    </header>
  );
}
