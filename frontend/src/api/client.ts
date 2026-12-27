import type {
  ApiError,
  BanditStateResponse,
  ChaosProfile,
  CreatePaymentRequest,
  PaymentCallOutcome,
  PaymentResponse,
  PspId,
  PspStats,
  ResetRoutingStateResponse,
  RoutingMode,
  RoutingStrategyResponse,
  UpdateStrategyResponse,
} from '../types/api';

const ORCHESTRATOR_BASE = '/api/orchestrator';
const SIMULATOR_BASE = '/api/simulator';

async function safeJson<T>(res: Response): Promise<T | null> {
  const text = await res.text();
  if (!text) return null;
  try {
    return JSON.parse(text) as T;
  } catch {
    return null;
  }
}

function isPaymentResponse(body: unknown): body is PaymentResponse {
  return (
    typeof body === 'object' &&
    body !== null &&
    'paymentId' in body &&
    'status' in body &&
    'attempts' in body
  );
}

/**
 * PayMesh intentionally returns PaymentResponse bodies on 200, 202, 402, and 502,
 * and ApiError on 400/409/503. Always parse JSON before classifying.
 */
export async function createPayment(
  payload: CreatePaymentRequest,
  headers: { idempotencyKey: string; merchantId: string },
  signal?: AbortSignal,
): Promise<PaymentCallOutcome> {
  const started = performance.now();
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/payments`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': headers.idempotencyKey,
      'X-Merchant-Id': headers.merchantId,
    },
    body: JSON.stringify(payload),
    signal,
  });

  const clientDurationMs = Math.round(performance.now() - started);
  const body = await safeJson<PaymentResponse | ApiError>(res);

  if (isPaymentResponse(body)) {
    return {
      httpStatus: res.status,
      payment: body,
      idempotencyKey: headers.idempotencyKey,
      merchantId: headers.merchantId,
      cardBin: payload.cardBin,
      clientDurationMs,
    };
  }

  return {
    httpStatus: res.status,
    error: (body as ApiError) ?? {
      code: `HTTP_${res.status}`,
      message: res.statusText || 'Unexpected empty response',
    },
    idempotencyKey: headers.idempotencyKey,
    merchantId: headers.merchantId,
    cardBin: payload.cardBin,
    clientDurationMs,
  };
}

export async function getPayment(paymentId: string): Promise<PaymentResponse> {
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/payments/${encodeURIComponent(paymentId)}`);
  const body = await safeJson<PaymentResponse | ApiError>(res);
  if (!res.ok || !isPaymentResponse(body)) {
    const err = body as ApiError | null;
    throw new Error(err?.message || err?.code || `Failed to fetch payment (${res.status})`);
  }
  return body;
}

export async function getRoutingStrategy(): Promise<RoutingStrategyResponse> {
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/admin/routing-strategy`);
  const body = await safeJson<RoutingStrategyResponse | ApiError>(res);
  if (!res.ok || !body || !('strategy' in body)) {
    throw new Error(`Admin API unavailable (${res.status}) — check that the orchestrator is running and supports the admin routing API.`);
  }
  return body;
}

export async function setRoutingStrategy(strategy: RoutingMode): Promise<UpdateStrategyResponse> {
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/admin/routing-strategy`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ strategy }),
  });
  const body = await safeJson<UpdateStrategyResponse | ApiError>(res);
  if (!res.ok || !body || !('strategy' in body)) {
    const err = body as ApiError | null;
    throw new Error(err?.message || `Failed to update strategy (${res.status})`);
  }
  return body;
}

export async function getBanditState(): Promise<BanditStateResponse> {
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/admin/bandit-state`);
  const body = await safeJson<BanditStateResponse | ApiError>(res);
  if (!res.ok || !body || !('breakers' in body)) {
    throw new Error(`Bandit state unavailable (${res.status})`);
  }
  return body;
}

export async function resetRoutingState(): Promise<ResetRoutingStateResponse> {
  const res = await fetch(`${ORCHESTRATOR_BASE}/v1/admin/reset-routing-state`, {
    method: 'POST',
  });
  const body = await safeJson<ResetRoutingStateResponse | ApiError>(res);
  if (!res.ok || !body || !('deletedKeys' in body)) {
    throw new Error(`Failed to reset routing state (${res.status})`);
  }
  return body;
}

export async function getChaosStats(): Promise<PspStats[]> {
  const res = await fetch(`${SIMULATOR_BASE}/chaos/stats`);
  const body = await safeJson<PspStats[]>(res);
  if (!res.ok || !Array.isArray(body)) {
    throw new Error(`PSP simulator unavailable (${res.status})`);
  }
  return body;
}

export async function getChaosProfile(pspId: PspId): Promise<ChaosProfile> {
  const res = await fetch(`${SIMULATOR_BASE}/chaos/${pspId}`);
  const body = await safeJson<ChaosProfile>(res);
  if (!res.ok || !body) {
    throw new Error(`Failed to fetch chaos profile for ${pspId}`);
  }
  return body;
}

export async function setChaosProfile(pspId: PspId, profile: ChaosProfile): Promise<ChaosProfile> {
  const res = await fetch(`${SIMULATOR_BASE}/chaos/${pspId}`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(profile),
  });
  const body = await safeJson<ChaosProfile>(res);
  if (!res.ok || !body) {
    throw new Error(`Failed to update chaos profile for ${pspId}`);
  }
  return body;
}

export async function resetAllChaos(): Promise<void> {
  const res = await fetch(`${SIMULATOR_BASE}/chaos`, { method: 'DELETE' });
  if (!res.ok) {
    throw new Error(`Failed to reset chaos profiles (${res.status})`);
  }
}
