# PayMesh

Adaptive multi-PSP payment orchestrator. This branch implements **Milestone 1: the correctness core**.
Debezium, Redpanda, Redis and the Thompson-sampling router are deliberately not here yet.

## Stack (all versions verified to resolve on 2026-12-14)

| Component | Version |
|---|---|
| Java | 25 (Gradle toolchain; auto-provisioned via foojay if missing) |
| Spring Boot | 4.2.0 (Spring Framework 7.1.0, Hibernate 7.4, Jackson 3.1) |
| PostgreSQL | `postgres:18-alpine`, `wal_level=logical` |
| Flyway | 12.11.0 (Boot-managed) |
| Testcontainers | 2.0.5 (Boot-managed) |
| Gradle | 9.9.4 wrapper, Kotlin DSL |

Virtual threads are on (`spring.threads.virtual.enabled=true`) in both services.

## Modules

```
orchestrator/    :8080  Spring Boot service
  api/           POST /v1/payments, GET /v1/payments/{id}
  core/          PaymentOrchestrationService, PaymentTxHelper (TX-1 / TX-2), OutcomeClassifier
  routing/       RoutingStrategy + StaticPriorityRouter (PSP_A > PSP_B > PSP_C)
  psp/           PspClient (RestClient on JDK HttpClient: 500ms connect, 2000ms read, 800ms inquiry)
  persistence/   JPA entities (@Version on payments), outbox writer
  resources/db/migration/V1__init_schema.sql
psp-simulator/   :8081  PSP_A / PSP_B / PSP_C with /chaos fault injection
infra/           docker-compose.yml (Postgres 18 + both services)
docs/adr/        ADR 001: split transactions around PSP IO
```

## Run

```bash
./gradlew test                                   # needs Docker for Testcontainers
docker compose -f infra/docker-compose.yml up --build
```

```bash
curl -X PUT localhost:8081/chaos/PSP_A -H 'Content-Type: application/json' \
  -d '{"timeoutDropRate": 1.0}'
curl -X POST localhost:8080/v1/payments -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' -H 'X-Merchant-Id: m1' \
  -d '{"amountMinor": 49900, "currency": "INR", "cardBin": "424242", "cardToken": "tok_xxx"}'
```

## Payment flow

1. **TX-1** `reservePayment`: `INSERT ... ON CONFLICT DO NOTHING` on `(merchant_id, merchant_idempotency_key)`.
   The winner inserts the payment (`PROCESSING`) and attempt #1 (`IN_FLIGHT`, `psp_attempt_key = paymentId:1`).
   Duplicates get the existing payment: cached result if terminal, `202` if in progress, `409
   IDEMPOTENCY_PAYLOAD_MISMATCH` if the payload differs.
2. **IO**, no connection held: `POST /psp/{id}/authorize` with `Idempotency-Key: <psp_attempt_key>`.
3. **OutcomeClassifier**, then **TX-2** (each TX-2 inserts and deletes its `outbox_events` rows):

| Outcome | Examples | Result |
|---|---|---|
| `SUCCEEDED` | 200 CAPTURED | payment `SUCCEEDED`, `200` |
| `HARD_DECLINE` | 402 HARD, unreadable 402, other 4xx | payment `DECLINED`, `402`, **no failover** |
| `RETRYABLE_FAILURE` | 429, 503, connection refused / connect timeout, 402 SOFT | attempt `FAILED_RETRYABLE`, fail over (max 2) |
| `AMBIGUOUS_TIMEOUT` | read timeout, 500/502/504, reset, unreadable 2xx | attempt `ATTEMPT_UNKNOWN`, then one 800ms status inquiry |

After an ambiguous outcome the status inquiry decides: `CAPTURED` finalizes as `SUCCEEDED`; an explicit `NOT_FOUND` or
`FAILED` marks the attempt `FAILED_RETRYABLE` and fails over; anything else (`PENDING`, `PROCESSING`, `AUTHORIZED`,
any 5xx, a timeout or an unreadable body) parks the payment in
`PENDING_RECONCILIATION` with `next_reconcile_at = now() + 5s`, emits `payment.reconcile.required`, and returns `202`.
If all failovers are used up without any charge, the payment is `FAILED` (`502`).

## PSP simulator chaos profile

`PUT /chaos/{pspId}` (partial bodies are fine; omitted fields mean "no fault"):

| Field | Effect |
|---|---|
| `baseLatencyMs`, `p99LatencyMs` | latency per authorize (p99 used for ~1% of calls) |
| `softDeclineRate`, `hardDeclineRate` | 402 with `declineType` SOFT / HARD |
| `timeoutDropRate` | **charge is captured and stored**, then the response is held `dropDelayMs` (default 5s) |
| `requestLossRate` | nothing stored, response held `dropDelayMs` (status inquiry says NOT_FOUND) |
| `unavailableRate` | 503 without processing |
| `statusInquiryFailureRate` | status inquiry stalls `inquiryStallMs` (default 3s), then 504 |
| `statusInquiryStatusOverride` | status inquiry answers 200 with this status (e.g. `PENDING`, `PROCESSING`, `FAILED`) |
| `statusInquiryHttpStatus` | status inquiry answers with this HTTP error code (e.g. `503`) |
| `binOverrides` | per-BIN latency / decline / drop overrides |
| `duplicateWebhookRate`, `outOfOrderWebhookRate` | accepted, used from Milestone 2 |

Also: `GET /chaos/{pspId}`, `GET /chaos/{pspId}/stats`, `GET /chaos/stats`, `DELETE /chaos` (reset all),
`GET /psp/{pspId}/payments/{pspAttemptKey}`, `POST /psp/{pspId}/refunds` (idempotent).

## Milestone 1 gate: `PaymentInvariantsIT`

Real orchestrator + PostgreSQL 18 (Testcontainers) + the real simulator booted in-process on a random port,
so timeouts and dropped responses go over real sockets. After every test it also asserts `outbox_events` is empty.

| Test | Asserts |
|---|---|
| 50 concurrent duplicate requests | 1 payment row, 1 attempt, 1 PSP authorize call, 1 capture; all responses 200/202 with one paymentId |
| Hard decline | 402, 1 attempt, 0 calls to PSP_B/PSP_C |
| Ambiguous timeout, PSP-A charged | inquiry finds CAPTURED, 200, 1 attempt, 0 failovers, 1 capture total |
| Ambiguous timeout, PSP-A never got it | inquiry NOT_FOUND, failover to PSP_B, 1 capture total |
| Ambiguous timeout + inquiry fails | 202, `PENDING_RECONCILIATION`, attempt `ATTEMPT_UNKNOWN` with `next_reconcile_at` ≈ now+5s, 0 failovers |
| HikariCP during a ~2s PSP stall | 40 concurrent payments (4x pool), 0 active connections and 0 waiting threads mid-stall |
| Outbox reaches the WAL | table stays empty, `pg_stat_user_tables` `n_tup_ins`/`n_tup_del` each +2, and a `test_decoding` slot sees 2 `INSERT`s + 2 `DELETE`s on `outbox_events` |
| Inquiry in an intermediate state | `PENDING` / `PROCESSING` / `AUTHORIZED` / 500 / 502 / 503 all give 202 + `ATTEMPT_UNKNOWN`, no failover; explicit `FAILED` fails over |
| Extras | soft-decline failover, failover cap (3 attempts → `FAILED`), replay without a second PSP call, 409 on payload mismatch |

Plus `OutcomeClassifierTest` unit tests for each bucket.

## CI

`.github/workflows/ci.yml` runs on every push and pull request: `./gradlew clean check` on Java 25 (Temurin) with
Testcontainers, and a `docker build` of both images (`orchestrator`, `psp-simulator`).

## Notes

- `spring.jpa.open-in-view=false` is load-bearing. With it on, the Hikari test fails (20 of 40 requests
  get HTTP 500 from pool exhaustion), which is the negative control for the split-transaction design.
- The schema has no request-hash column, so payload mismatch compares the stored amount, currency, BIN and token.
- If Docker Hub rate-limits image pulls, pre-pull `postgres:18-alpine` from a mirror and `docker tag` it.
