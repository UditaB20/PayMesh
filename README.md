# PayMesh

Adaptive multi-PSP payment orchestrator.

- **Milestone 1, correctness core:** split transactions around PSP IO, the 4-way outcome classifier, failover, and the chaos simulator.
- **Milestone 2, CDC and async recovery:** Debezium WAL outbox to Redpanda, signed idempotent monotonic webhooks,
  the lease-based reconciler, split-brain auto-refund, and end-to-end OpenTelemetry traces.

Redis, the Thompson-sampling router, circuit breakers and k6 load tests are Milestone 3 and are not here yet.

## Stack (all versions verified to resolve on 2026-12-14)

| Component | Version |
|---|---|
| Java | 25 (Gradle toolchain; auto-provisioned via foojay if missing) |
| Spring Boot | 4.2.0 (Spring Framework 7.1.0, Hibernate 7.4, Jackson 3.1) |
| PostgreSQL | `postgres:18-alpine`, `wal_level=logical` |
| Flyway | 12.11.0 (Boot-managed) |
| Testcontainers | 2.0.5 (Boot-managed) |
| Gradle | 9.9.4 wrapper, Kotlin DSL |
| Debezium Server | `quay.io/debezium/server:3.7.1.Final` (`pgoutput`, outbox `EventRouter`) |
| Redpanda | `redpandadata/redpanda:v26.3.2` (Kafka API; Spring Kafka 4.4 client) |
| Tracing | `spring-boot-starter-opentelemetry` (OTel SDK 1.68, Micrometer Tracing 1.8), Jaeger `2.14.0` |

Virtual threads are on (`spring.threads.virtual.enabled=true`) in both services.

## Modules

```
orchestrator/      :8080  Spring Boot service
  api/             POST /v1/payments, GET /v1/payments/{id}, POST /v1/webhooks/{pspId} (HMAC-SHA256)
  core/            PaymentOrchestrationService, PaymentTxHelper (TX-1 / TX-2), OutcomeClassifier,
                   SettlementRules (capture/no-charge rules shared by all paths), AttemptRank, PaymentEvents
  core/webhook/    WebhookTxHelper: dedup + monotonic apply in one transaction
  reconciliation/  ReconciliationWorker (TX-A claim / IO / TX-B apply), CompensatingRefundService, RefundRetrySweeper
  messaging/       PaymentEventsConsumer (Redpanda), TraceparentSupport
  routing/         RoutingStrategy + StaticPriorityRouter (PSP_A > PSP_B > PSP_C)
  psp/             PspClient (RestClient on JDK HttpClient: 500ms connect, 2000ms read, 800ms inquiry)
  persistence/     JPA entities (@Version on payments), outbox writer
  resources/db/migration/V1__init_schema.sql, V2__milestone2_cdc_and_reconciliation.sql
psp-simulator/     :8081  PSP_A / PSP_B / PSP_C with /chaos fault injection and signed webhooks
infra/             docker-compose.yml, debezium/application.properties
docs/adr/          ADR 001 split transactions, ADR 002 CDC outbox + async reconciliation
```

## Run

```bash
./gradlew test                                   # needs Docker for Testcontainers
docker compose -f infra/docker-compose.yml up --build
```

Compose starts Postgres 18, Redpanda, Debezium Server, Jaeger, the simulator and the orchestrator. The Jaeger UI
is at http://localhost:16686, and Redpanda is at `localhost:19092` from the host.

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
| `webhookUrl`, `webhookDelayMs` | where and how late this PSP sends signed webhooks (default `psp.webhooks.base-url/{pspId}`) |
| `duplicateWebhookRate` | each webhook is delivered twice with the same `providerEventId` |
| `outOfOrderWebhookRate` | a charge's webhooks are delivered newest first (`CAPTURED` before `AUTHORIZED`) |
| `ghostCaptureRate` | the request looks lost (504, inquiry `NOT_FOUND`) but is captured `dropDelayMs` later: the split-brain case |
| `postProcessingLatencyMs` | delay after the charge is stored, so webhooks can overtake the response |
| `inquiryLatencyMs` | latency added to every status inquiry |

Also: `GET /chaos/{pspId}`, `GET /chaos/{pspId}/stats`, `GET /chaos/stats`, `DELETE /chaos` (reset all),
`GET /psp/{pspId}/payments/{pspAttemptKey}`, `POST /psp/{pspId}/refunds` (idempotent), and
`POST /chaos/{pspId}/emit-webhook` (deterministic webhook: `pspAttemptKey`, `eventType`, optional
`providerEventId`, `copies`, `concurrent`, `materializeCharge`).

Webhooks are JSON bodies `{providerEventId, pspAttemptKey, pspTransactionId, eventType, eventTimestamp, ...}`, with
`eventType` one of `AUTHORIZED`, `CAPTURED`, `FAILED` or `REFUNDED`. They are signed with `X-Signature` (hex
HMAC-SHA256 of the raw body) using a per-PSP secret: `psp.webhooks.secrets.*` in the simulator and
`paymesh.webhooks.secrets.*` in the orchestrator.

## Milestone 2 design

Full rationale in [ADR 002](docs/adr/002-cdc-outbox-and-async-reconciliation.md).

- **CDC outbox:** TX-2 inserts and deletes `outbox_events` rows, and Debezium Server streams the WAL INSERTs to
  `paymesh.payment.state.changed`, `paymesh.payment.attempt.telemetry` and `paymesh.payment.reconcile.required`.
  Each record is keyed by payment id, carries `eventType`, `traceparent` and `id` headers, and has a plain JSON payload.
  Debezium's heartbeat updates `debezium_heartbeat` every 10s, and `max_slot_wal_keep_size=2GB` caps the WAL a slot can pin.
- **Webhooks:** `401` on a bad signature. Dedup and state change happen in one transaction. Attempt rank is monotonic
  (`CREATED < IN_FLIGHT/ATTEMPT_UNKNOWN < AUTHORIZED < SUCCEEDED/HARD_DECLINED/FAILED_RETRYABLE < VOIDED/REFUNDED`),
  so older events are recorded and ignored.
- **Locking:** every state change locks `payments` and then the attempt (`FOR UPDATE`).
- **Reconciler:** runs every 2s. TX-A claims up to 50 attempts with `SKIP LOCKED` and a 30s lease. Inquiries then
  run on virtual threads with no transaction open. TX-B applies the result, fenced by the lease timestamp. Backoff
  is `5s, 15s, 45s, 120s, 300s`, then `RECONCILE_EXHAUSTED`.
- **Split-brain auto-refund:** a confirmed capture on a non-winning attempt inserts `compensating_refunds`, and the
  `ON CONFLICT (duplicate_attempt_id)` winner makes the refund call with `Idempotency-Key: refund:<attempt>` after
  commit. TX-2 then marks it `COMPLETED` and the attempt `REFUNDED`, and increments `paymesh_split_brain_refunds_total`.
- **Tracing:** the request span's `traceparent` is stored on each outbox row. The Kafka consumer continues it, so
  one trace runs from the HTTP request through the outbox and Redpanda to the consumer.

Metrics on `/actuator/prometheus`: `paymesh_split_brain_refunds_total`, `paymesh_split_brain_detected_total`,
`paymesh_reconcile_results_total{result}`, `paymesh_reconcile_exhausted_total`,
`paymesh_webhooks_processed_total{psp,type,disposition}`, `paymesh_webhooks_rejected_total`, and
`paymesh_events_consumed_total{topic,eventType}`.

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

Plus `OutcomeClassifierTest` unit tests for each bucket. This suite runs with the Milestone 2 workers turned
off so its exact PSP call counts stay meaningful.

## Milestone 2 gates (`orchestrator/src/test/java/com/paymesh/m2`)

One Docker network, started once per JVM: PostgreSQL 18, Redpanda, and Debezium Server running this repo's
`infra/debezium/application.properties`. The orchestrator and the simulator run in-process.

| Gate | Test | Asserts |
|---|---|---|
| 1 CDC outbox | `CdcOutboxIT` | 40 mixed payments: `outbox_events` is never above 0 rows. The set of outbox event ids in the WAL (read with a `test_decoding` slot) equals the set consumed from Redpanda, with no tombstones, clean JSON payloads, key = payment id, and one partition per payment. The heartbeat row advances and the slot is active |
| 2 Webhook chaos | `WebhookChaosIT` | Missing, wrong, other-PSP or tampered signatures get `401` with no row written. `CAPTURED` before `AUTHORIZED` (both duplicated) beats the sync response and the late `AUTHORIZED` is `IGNORED_REGRESSION`. A burst of 120 payments with 30% duplicates and 20% reorders: one dedup row per event, applied webhooks only climb in rank, every attempt's full telemetry history on Redpanda is strictly increasing, and there is exactly one `PaymentSucceeded` per payment |
| 3 Async reconciliation | `ReconciliationIT` | Parked payments settle `SUCCEEDED` (charged) or `FAILED` (`NOT_FOUND`) once inquiries recover, with no failover. 20 concurrent 600ms inquiries show 0 samples with an active Hikari connection. Concurrent TX-A claims are disjoint and leased. `RECONCILE_EXHAUSTED` after the backoff schedule, and a late webhook still settles it |
| 4 Split-brain refund | `SplitBrainRefundIT` | Ghost capture on PSP_A, failover to PSP_B, then a late `CAPTURED` x2 concurrently plus a redelivery: 1 `COMPLETED` refund row, 1 refund on PSP_A, net charges 1, `paymesh_split_brain_refunds_total` +1, attempt 1 `REFUNDED`, winner unchanged. The same holds when the reconciler finds the duplicate |
| 5 Trace propagation | `TracePropagationIT` | The traceId sent with `POST /v1/payments` is the traceId of the Kafka `traceparent` header and of the consumer span |

Unit tests: `AttemptRankTest` (transition table), `WebhookSignatureVerifierTest` and `WebhookSignerTest` (RFC 4231
vector), and `ReconcilePropertiesTest` (backoff schedule).

## CI

`.github/workflows/ci.yml` runs on every push and pull request: `./gradlew clean check` on Java 25 (Temurin) with
Testcontainers, and a `docker build` of both images (`orchestrator`, `psp-simulator`).

## Notes

- `spring.jpa.open-in-view=false` is load-bearing. With it on, the Hikari test fails (20 of 40 requests
  get HTTP 500 from pool exhaustion), which is the negative control for the split-transaction design.
- The schema has no request-hash column, so payload mismatch compares the stored amount, currency, BIN and token.
- If Docker Hub rate-limits image pulls, pre-pull `postgres:18-alpine` / `redpandadata/redpanda:v26.3.2` from a mirror
  and `docker tag` them.
- Override the Debezium image for tests with `-Dpaymesh.debezium.image=...`. If quay.io is unreachable, you can build
  an equivalent image from `io.debezium:debezium-server-dist:3.7.1.Final` on Maven Central.
