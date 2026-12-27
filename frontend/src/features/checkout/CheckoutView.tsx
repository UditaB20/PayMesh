import { useEffect, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import {
  AlertTriangle,
  CheckCircle2,
  Clock,
  Copy,
  RefreshCw,
  Search,
  Send,
  XCircle,
} from 'lucide-react';
import { createPayment, getPayment } from '../../api/client';
import type { PaymentCallOutcome, PaymentResponse, PaymentStatus } from '../../types/api';
import { formatMinor, generateIdempotencyKey, parseDecimalToMinor } from '../../utils/money';

const STORAGE_KEY = 'paymesh_recent_payments_v1';
const PRESET_BINS = ['411111', '424242', '555555'];

interface StoredPaymentEntry {
  paymentId: string;
  idempotencyKey: string;
  merchantId: string;
  cardBin: string;
  httpStatus: number;
  payment: PaymentResponse;
}

function isTerminal(status?: PaymentStatus): boolean {
  return status === 'SUCCEEDED' || status === 'DECLINED' || status === 'FAILED';
}

function statusBadge(status: string): string {
  switch (status) {
    case 'SUCCEEDED':
      return 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30';
    case 'DECLINED':
    case 'HARD_DECLINED':
      return 'bg-amber-500/15 text-amber-300 border-amber-500/30';
    case 'FAILED':
    case 'FAILED_RETRYABLE':
      return 'bg-rose-500/15 text-rose-300 border-rose-500/30';
    case 'PENDING_RECONCILIATION':
    case 'PROCESSING':
    case 'ATTEMPT_UNKNOWN':
    case 'IN_FLIGHT':
      return 'bg-sky-500/15 text-sky-300 border-sky-500/30';
    case 'REFUNDED':
      return 'bg-purple-500/15 text-purple-300 border-purple-500/30';
    default:
      return 'bg-slate-800 text-slate-300 border-slate-700';
  }
}

export function CheckoutView() {
  const [merchantId, setMerchantId] = useState('m1');
  const [amountInput, setAmountInput] = useState('499.00');
  const [currency, setCurrency] = useState('INR');
  const [cardBin, setCardBin] = useState('411111');
  const [cardToken, setCardToken] = useState('tok_demo_card_01');
  const [idempotencyKey, setIdempotencyKey] = useState(() => generateIdempotencyKey('pay'));

  const [submitting, setSubmitting] = useState(false);
  const [lastOutcome, setLastOutcome] = useState<PaymentCallOutcome | null>(null);
  const [selectedPaymentId, setSelectedPaymentId] = useState<string | null>(null);
  const [lookupId, setLookupId] = useState('');
  const [lookupError, setLookupError] = useState<string | null>(null);

  const [history, setHistory] = useState<StoredPaymentEntry[]>(() => {
    try {
      const raw = localStorage.getItem(STORAGE_KEY);
      return raw ? (JSON.parse(raw) as StoredPaymentEntry[]) : [];
    } catch {
      return [];
    }
  });

  useEffect(() => {
    try {
      localStorage.setItem(STORAGE_KEY, JSON.stringify(history.slice(0, 30)));
    } catch {
      // ignore storage quota errors
    }
  }, [history]);

  const selectedEntry = history.find((h) => h.paymentId === selectedPaymentId) ?? null;

  // Smart polling when a payment is parked (202 PENDING_RECONCILIATION / PROCESSING)
  const { data: livePayment, isFetching: pollingPayment } = useQuery({
    queryKey: ['payment', selectedPaymentId],
    queryFn: () => getPayment(selectedPaymentId!),
    enabled: Boolean(selectedPaymentId),
    refetchInterval: (query) => {
      const status = query.state.data?.status ?? selectedEntry?.payment.status;
      return isTerminal(status) ? false : 2000;
    },
  });

  useEffect(() => {
    if (!livePayment) return;
    setHistory((prev) =>
      prev.map((item) =>
        item.paymentId === livePayment.paymentId ? { ...item, payment: livePayment } : item,
      ),
    );
  }, [livePayment]);

  const inspectedPayment = livePayment ?? selectedEntry?.payment ?? null;

  async function submitPayment(overrideAmountMinor?: number, useFreshKey = false) {
    const parsedMinor = overrideAmountMinor ?? parseDecimalToMinor(amountInput);
    if (!parsedMinor) {
      setLastOutcome({
        httpStatus: 400,
        error: { code: 'CLIENT_VALIDATION', message: 'Enter a valid positive amount (up to 2 decimals).' },
        idempotencyKey,
        merchantId,
        cardBin,
        clientDurationMs: 0,
      });
      return;
    }

    const keyToUse = useFreshKey ? generateIdempotencyKey('pay') : idempotencyKey;
    if (useFreshKey) setIdempotencyKey(keyToUse);

    setSubmitting(true);
    try {
      const outcome = await createPayment(
        {
          amountMinor: parsedMinor,
          currency: currency.toUpperCase(),
          cardBin: cardBin.trim(),
          cardToken: cardToken.trim(),
        },
        { idempotencyKey: keyToUse, merchantId: merchantId.trim() },
      );
      setLastOutcome(outcome);
      if (outcome.payment) {
        const entry: StoredPaymentEntry = {
          paymentId: outcome.payment.paymentId,
          idempotencyKey: keyToUse,
          merchantId: merchantId.trim(),
          cardBin: cardBin.trim(),
          httpStatus: outcome.httpStatus,
          payment: outcome.payment,
        };
        setHistory((prev) => [entry, ...prev.filter((p) => p.paymentId !== entry.paymentId)].slice(0, 30));
        setSelectedPaymentId(outcome.payment.paymentId);
      }
    } catch (err) {
      setLastOutcome({
        httpStatus: 0,
        error: {
          code: 'NETWORK_ERROR',
          message: err instanceof Error ? err.message : 'Unable to reach orchestrator on :8080',
        },
        idempotencyKey: keyToUse,
        merchantId,
        cardBin,
        clientDurationMs: 0,
      });
    } finally {
      setSubmitting(false);
    }
  }

  async function handleLookup(e: React.FormEvent) {
    e.preventDefault();
    const id = lookupId.trim();
    if (!id) return;
    setLookupError(null);
    try {
      const payment = await getPayment(id);
      const entry: StoredPaymentEntry = {
        paymentId: payment.paymentId,
        idempotencyKey: 'lookup',
        merchantId: '-',
        cardBin: '-',
        httpStatus: 200,
        payment,
      };
      setHistory((prev) => [entry, ...prev.filter((p) => p.paymentId !== payment.paymentId)].slice(0, 30));
      setSelectedPaymentId(payment.paymentId);
      setLookupId('');
    } catch (err) {
      setLookupError(err instanceof Error ? err.message : 'Payment not found');
    }
  }

  return (
    <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
      {/* Left: Payment submission & Idempotency Playground */}
      <section className="space-y-4 lg:col-span-5">
        <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
          <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
            Create Payment (POST /v1/payments)
          </h2>

          <div className="mt-4 space-y-4">
            <div className="grid grid-cols-2 gap-3">
              <label className="block text-xs text-slate-400">
                X-Merchant-Id
                <input
                  value={merchantId}
                  onChange={(e) => setMerchantId(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-sm text-white focus:border-indigo-500 focus:outline-none"
                />
              </label>

              <label className="block text-xs text-slate-400">
                Currency
                <select
                  value={currency}
                  onChange={(e) => setCurrency(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-sm text-white focus:border-indigo-500 focus:outline-none"
                >
                  <option value="INR">INR</option>
                  <option value="USD">USD</option>
                  <option value="EUR">EUR</option>
                </select>
              </label>
            </div>

            <div className="grid grid-cols-2 gap-3">
              <label className="block text-xs text-slate-400">
                Amount ({currency})
                <input
                  value={amountInput}
                  onChange={(e) => setAmountInput(e.target.value)}
                  placeholder="499.00"
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-sm text-white focus:border-indigo-500 focus:outline-none"
                />
                <span className="mt-1 block text-[11px] text-slate-500">
                  Minor units: {parseDecimalToMinor(amountInput) ?? 'invalid'}
                </span>
              </label>

              <label className="block text-xs text-slate-400">
                Card Token
                <input
                  value={cardToken}
                  onChange={(e) => setCardToken(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-sm text-white focus:border-indigo-500 focus:outline-none"
                />
              </label>
            </div>

            <div>
              <span className="block text-xs text-slate-400">Card BIN (6 digits)</span>
              <div className="mt-1 flex items-center gap-2">
                <input
                  value={cardBin}
                  onChange={(e) => setCardBin(e.target.value)}
                  maxLength={6}
                  className="w-28 rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-sm text-white focus:border-indigo-500 focus:outline-none"
                />
                {PRESET_BINS.map((bin) => (
                  <button
                    key={bin}
                    type="button"
                    onClick={() => setCardBin(bin)}
                    className={`rounded-md border px-2.5 py-1.5 font-mono text-xs transition ${
                      cardBin === bin
                        ? 'border-indigo-500 bg-indigo-500/20 text-indigo-200'
                        : 'border-slate-700 bg-slate-950 text-slate-400 hover:text-white'
                    }`}
                  >
                    {bin}
                  </button>
                ))}
              </div>
            </div>

            <div>
              <span className="block text-xs text-slate-400">Idempotency-Key</span>
              <div className="mt-1 flex gap-2">
                <input
                  value={idempotencyKey}
                  onChange={(e) => setIdempotencyKey(e.target.value)}
                  className="flex-1 rounded-lg border border-slate-700 bg-slate-950 px-3 py-2 font-mono text-xs text-white focus:border-indigo-500 focus:outline-none"
                />
                <button
                  type="button"
                  onClick={() => setIdempotencyKey(generateIdempotencyKey('pay'))}
                  className="rounded-lg border border-slate-700 bg-slate-800 px-3 py-2 text-xs text-slate-200 hover:bg-slate-700"
                  title="Generate new Idempotency-Key"
                >
                  <RefreshCw className="h-4 w-4" />
                </button>
              </div>
            </div>

            <div className="flex flex-wrap gap-2 pt-2">
              <button
                type="button"
                disabled={submitting}
                onClick={() => submitPayment(undefined, false)}
                className="inline-flex flex-1 items-center justify-center gap-2 rounded-lg bg-indigo-600 px-4 py-2.5 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
              >
                <Send className="h-4 w-4" />
                {submitting ? 'Authorizing...' : 'Send Payment'}
              </button>

              <button
                type="button"
                disabled={submitting}
                onClick={() => submitPayment(undefined, true)}
                className="rounded-lg border border-slate-700 bg-slate-800 px-3 py-2.5 text-xs font-medium text-slate-200 hover:bg-slate-700 disabled:opacity-50"
              >
                New Key & Send
              </button>
            </div>

            <div className="rounded-lg border border-slate-800 bg-slate-950/70 p-3">
              <p className="text-xs font-medium text-slate-300">Idempotency Invariant Tests</p>
              <div className="mt-2 flex flex-wrap gap-2">
                <button
                  type="button"
                  disabled={submitting}
                  onClick={() => submitPayment(undefined, false)}
                  className="inline-flex items-center gap-1.5 rounded-md border border-emerald-500/30 bg-emerald-500/10 px-2.5 py-1.5 text-xs text-emerald-300 hover:bg-emerald-500/20"
                >
                  <Copy className="h-3.5 w-3.5" /> Replay Same Key
                </button>
                <button
                  type="button"
                  disabled={submitting}
                  onClick={() => {
                    const base = parseDecimalToMinor(amountInput) ?? 49900;
                    submitPayment(base + 100, false);
                  }}
                  className="inline-flex items-center gap-1.5 rounded-md border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-300 hover:bg-amber-500/20"
                >
                  <AlertTriangle className="h-3.5 w-3.5" /> Mutate Amount → 409
                </button>
              </div>
            </div>
          </div>
        </div>

        {/* Last HTTP Response Banner */}
        {lastOutcome && (
          <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-4 text-xs">
            <div className="flex items-center justify-between">
              <span className="font-semibold text-slate-300">Last HTTP Response</span>
              <span className="font-mono text-slate-400">
                HTTP {lastOutcome.httpStatus || 'ERR'} · {lastOutcome.clientDurationMs} ms
              </span>
            </div>
            {lastOutcome.error ? (
              <div className="mt-2 rounded-lg border border-rose-500/30 bg-rose-500/10 p-3 text-rose-200">
                <div className="font-mono font-semibold">
                  {lastOutcome.error.code ?? lastOutcome.error.error}
                </div>
                <div className="mt-0.5 text-rose-300/90">{lastOutcome.error.message}</div>
              </div>
            ) : (
              lastOutcome.payment && (
                <div className="mt-2 flex items-center justify-between rounded-lg border border-slate-800 bg-slate-950 p-3">
                  <div>
                    <div className="font-mono text-slate-200">{lastOutcome.payment.paymentId}</div>
                    <div className="mt-0.5 text-slate-400">
                      Strategy: {lastOutcome.payment.routingStrategy ?? 'STATIC'} · Attempts:{' '}
                      {lastOutcome.payment.attempts.length}
                    </div>
                  </div>
                  <span
                    className={`rounded-md border px-2 py-1 font-mono ${statusBadge(lastOutcome.payment.status)}`}
                  >
                    {lastOutcome.payment.status}
                  </span>
                </div>
              )
            )}
          </div>
        )}
      </section>

      {/* Right: Attempt Waterfall & Session History */}
      <section className="space-y-4 lg:col-span-7">
        {/* Lookup by UUID */}
        <form onSubmit={handleLookup} className="flex gap-2">
          <div className="relative flex-1">
            <Search className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-slate-500" />
            <input
              value={lookupId}
              onChange={(e) => setLookupId(e.target.value)}
              placeholder="Lookup any payment UUID via GET /v1/payments/{id}"
              className="w-full rounded-lg border border-slate-800 bg-slate-900 py-2 pl-9 pr-3 font-mono text-xs text-white placeholder:text-slate-500 focus:border-indigo-500 focus:outline-none"
            />
          </div>
          <button
            type="submit"
            className="rounded-lg border border-slate-700 bg-slate-800 px-4 py-2 text-xs font-medium text-slate-200 hover:bg-slate-700"
          >
            Inspect
          </button>
        </form>
        {lookupError && <p className="text-xs text-rose-400">{lookupError}</p>}

        {/* Inspected Payment Attempt Waterfall */}
        <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
                Attempt Waterfall & Settlement State
              </h2>
              {inspectedPayment && (
                <p className="mt-0.5 font-mono text-xs text-slate-400">
                  {inspectedPayment.paymentId}
                </p>
              )}
            </div>

            {inspectedPayment && (
              <div className="flex items-center gap-2">
                {!isTerminal(inspectedPayment.status) && (
                  <span className="inline-flex items-center gap-1 rounded-md bg-sky-500/15 px-2 py-1 text-xs text-sky-300">
                    <Clock className="h-3.5 w-3.5 animate-spin" />
                    {pollingPayment ? 'Polling reconciler...' : 'Auto-polling (2s)'}
                  </span>
                )}
                <span
                  className={`rounded-md border px-2.5 py-1 font-mono text-xs ${statusBadge(inspectedPayment.status)}`}
                >
                  {inspectedPayment.status}
                </span>
              </div>
            )}
          </div>

          {!inspectedPayment ? (
            <p className="mt-6 text-center text-sm text-slate-500">
              Submit a payment or look up a UUID to inspect its TX-1 / IO / TX-2 attempt chain.
            </p>
          ) : (
            <div className="mt-4 space-y-3">
              <div className="grid grid-cols-3 gap-3 rounded-lg bg-slate-950 p-3 text-xs">
                <div>
                  <span className="text-slate-500">Amount</span>
                  <div className="mt-0.5 font-mono text-sm text-white">
                    {formatMinor(inspectedPayment.amountMinor, inspectedPayment.currency)}
                  </div>
                </div>
                <div>
                  <span className="text-slate-500">Routing Strategy</span>
                  <div className="mt-0.5 font-mono text-sm text-indigo-300">
                    {inspectedPayment.routingStrategy ?? 'STATIC'}
                  </div>
                </div>
                <div>
                  <span className="text-slate-500">Attempts</span>
                  <div className="mt-0.5 font-mono text-sm text-white">
                    {inspectedPayment.attempts.length}
                  </div>
                </div>
              </div>

              <div className="space-y-2">
                {inspectedPayment.attempts.map((att) => {
                  const isWinner = att.attemptId === inspectedPayment.winningAttemptId;
                  return (
                    <div
                      key={att.attemptId}
                      className={`rounded-lg border p-3 text-xs ${
                        isWinner
                          ? 'border-emerald-500/40 bg-emerald-500/5'
                          : 'border-slate-800 bg-slate-950/70'
                      }`}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex items-center gap-2">
                          {isWinner ? (
                            <CheckCircle2 className="h-4 w-4 text-emerald-400" />
                          ) : att.status === 'ATTEMPT_UNKNOWN' ? (
                            <Clock className="h-4 w-4 text-sky-400" />
                          ) : (
                            <XCircle className="h-4 w-4 text-rose-400" />
                          )}
                          <span className="font-mono font-semibold text-white">
                            #{att.attemptNumber} · {att.pspId}
                          </span>
                          {isWinner && (
                            <span className="rounded bg-emerald-500/20 px-1.5 py-0.5 text-[10px] font-semibold uppercase text-emerald-300">
                              Winner
                            </span>
                          )}
                        </div>
                        <div className="flex items-center gap-2">
                          {att.latencyMs != null && (
                            <span className="font-mono text-slate-400">{att.latencyMs} ms</span>
                          )}
                          <span className={`rounded border px-2 py-0.5 font-mono ${statusBadge(att.status)}`}>
                            {att.status}
                          </span>
                        </div>
                      </div>
                      <div className="mt-2 flex flex-wrap gap-x-4 gap-y-1 font-mono text-[11px] text-slate-400">
                        <span>key: {att.pspAttemptKey}</span>
                        {att.outcomeCategory && <span>outcome: {att.outcomeCategory}</span>}
                        {att.declineCode && <span>decline: {att.declineCode}</span>}
                        {att.nextReconcileAt && (
                          <span className="text-sky-300">
                            nextReconcileAt: {new Date(att.nextReconcileAt).toLocaleTimeString()}
                          </span>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>
          )}
        </div>

        {/* Recent Session Payments */}
        <div className="rounded-xl border border-slate-800 bg-slate-900/70 p-5">
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold uppercase tracking-wider text-slate-300">
              Recent Session Payments ({history.length})
            </h2>
            {history.length > 0 && (
              <button
                type="button"
                onClick={() => {
                  setHistory([]);
                  setSelectedPaymentId(null);
                }}
                className="text-xs text-slate-400 hover:text-white"
              >
                Clear local log
              </button>
            )}
          </div>

          {history.length === 0 ? (
            <p className="mt-3 text-xs text-slate-500">No payments sent in this browser session yet.</p>
          ) : (
            <div className="mt-3 max-h-64 overflow-y-auto">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-slate-800 text-slate-400">
                  <tr>
                    <th className="py-2 pr-2">Payment ID</th>
                    <th className="py-2 pr-2">BIN</th>
                    <th className="py-2 pr-2">Amount</th>
                    <th className="py-2 pr-2">PSPs</th>
                    <th className="py-2 text-right">Status</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-800/70">
                  {history.map((item) => {
                    const selected = item.paymentId === selectedPaymentId;
                    return (
                      <tr
                        key={item.paymentId}
                        onClick={() => setSelectedPaymentId(item.paymentId)}
                        className={`cursor-pointer transition ${
                          selected ? 'bg-indigo-500/15' : 'hover:bg-slate-800/50'
                        }`}
                      >
                        <td className="py-2 pr-2 font-mono text-slate-200">
                          {item.paymentId.slice(0, 8)}…
                        </td>
                        <td className="py-2 pr-2 font-mono text-slate-400">{item.cardBin}</td>
                        <td className="py-2 pr-2 font-mono text-slate-200">
                          {formatMinor(item.payment.amountMinor, item.payment.currency)}
                        </td>
                        <td className="py-2 pr-2 font-mono text-slate-400">
                          {item.payment.attempts.map((a) => a.pspId).join(' → ')}
                        </td>
                        <td className="py-2 text-right">
                          <span
                            className={`rounded border px-1.5 py-0.5 font-mono text-[11px] ${statusBadge(item.payment.status)}`}
                          >
                            {item.payment.status}
                          </span>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </section>
    </div>
  );
}
