export type PspId = 'PSP_A' | 'PSP_B' | 'PSP_C';

export const PSP_IDS: PspId[] = ['PSP_A', 'PSP_B', 'PSP_C'];

export const PSP_FEES: Record<PspId, string> = {
  PSP_A: '1.8%',
  PSP_B: '2.0%',
  PSP_C: '2.2%',
};

export type RoutingMode = 'STATIC' | 'VANILLA_TS' | 'DISCOUNTED_CTX_TS';

export type PaymentStatus =
  | 'SUCCEEDED'
  | 'DECLINED'
  | 'FAILED'
  | 'PROCESSING'
  | 'PENDING_RECONCILIATION';

export interface CreatePaymentRequest {
  amountMinor: number;
  currency: string;
  cardBin: string;
  cardToken: string;
}

export interface AttemptResponse {
  attemptId: string;
  attemptNumber: number;
  pspId: PspId | string;
  pspAttemptKey: string;
  pspTransactionId?: string | null;
  status: string;
  outcomeCategory?: string | null;
  declineCode?: string | null;
  latencyMs?: number | null;
  nextReconcileAt?: string | null;
}

export interface PaymentResponse {
  paymentId: string;
  status: PaymentStatus;
  amountMinor: number;
  currency: string;
  winningAttemptId?: string | null;
  routingStrategy?: string | null;
  createdAt: string;
  updatedAt: string;
  attempts: AttemptResponse[];
}

export interface ApiError {
  code?: string;
  error?: string;
  message?: string;
}

export interface PaymentCallOutcome {
  httpStatus: number;
  payment?: PaymentResponse;
  error?: ApiError;
  idempotencyKey: string;
  merchantId: string;
  cardBin: string;
  clientDurationMs: number;
}

export interface RoutingStrategyResponse {
  strategy: RoutingMode;
  default: RoutingMode;
  available: RoutingMode[];
}

export interface UpdateStrategyResponse {
  strategy: RoutingMode;
  previous: RoutingMode;
}

export interface BreakerSnapshot {
  state: 'CLOSED' | 'OPEN' | 'HALF_OPEN' | 'DISABLED' | 'FORCED_OPEN' | string;
  failureRate: number;
  slowCallRate: number;
  bufferedCalls: number;
  failedCalls: number;
  slowCalls: number;
}

export interface BanditStateResponse {
  strategy: RoutingMode;
  breakers: Record<string, BreakerSnapshot>;
  keys: Record<string, Record<string, unknown>>;
}

export interface ResetRoutingStateResponse {
  deletedKeys: number;
  breakers: Record<string, BreakerSnapshot>;
}

export interface BinOverride {
  baseLatencyMs?: number;
  p99LatencyMs?: number;
  softDeclineRate?: number;
  hardDeclineRate?: number;
  timeoutDropRate?: number;
}

export interface ChaosProfile {
  baseLatencyMs?: number;
  p99LatencyMs?: number;
  softDeclineRate?: number;
  hardDeclineRate?: number;
  timeoutDropRate?: number;
  requestLossRate?: number;
  unavailableRate?: number;
  statusInquiryFailureRate?: number;
  duplicateWebhookRate?: number;
  outOfOrderWebhookRate?: number;
  dropDelayMs?: number;
  inquiryStallMs?: number;
  binOverrides?: Record<string, BinOverride>;
  statusInquiryStatusOverride?: string | null;
  statusInquiryHttpStatus?: number | null;
}

export interface PspStats {
  pspId: PspId | string;
  authorizeRequests: number;
  statusInquiries: number;
  captures: number;
  capturedNow: number;
  declined: number;
  refunds: number;
}
