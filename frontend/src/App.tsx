import { useState } from 'react';
import { TopBar, type ActiveTab } from './components/TopBar';
import { CheckoutView } from './features/checkout/CheckoutView';
import { RoutingConsoleView } from './features/routing/RoutingConsoleView';
import { ChaosLabView } from './features/chaos/ChaosLabView';

export function App() {
  const [activeTab, setActiveTab] = useState<ActiveTab>('checkout');

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100">
      <TopBar activeTab={activeTab} onTabChange={setActiveTab} />
      <main className="mx-auto max-w-7xl px-4 py-6">
        {activeTab === 'checkout' && <CheckoutView />}
        {activeTab === 'routing' && <RoutingConsoleView />}
        {activeTab === 'chaos' && <ChaosLabView />}
      </main>
    </div>
  );
}
