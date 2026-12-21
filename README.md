# PayMesh

PayMesh is a payment orchestrator that routes each card payment across three PSPs. It never charges a
customer twice, never holds a database connection while waiting on a PSP, and learns which PSP to use for each
card BIN from live traffic.

- **Milestone 1, correctness core:** split transactions around PSP IO, the 4-way outcome classifier, failover
  only after a provable no-charge, and the chaos simulator.
- **Milestone 2, CDC and async recovery:** a Debezium WAL outbox to Redpanda, signed, idempotent, monotonic
  webhooks, a lease-based reconciler, split-brain auto-refund, and end-to-end OpenTelemetry traces.
- **Milestone 3, adaptive routing:** a hierarchical discounted Thompson Sampling router with atomic Redis Lua
  state, programmatic Resilience4j circuit breakers, Prometheus and Grafana, and a k6 brownout benchmark.

## Architecture

```mermaid
flowchart LR
    client([Merchant]) -->|POST /v1/payments<br/>Idempotency-Key| api

    subgraph orch [orchestrator :8080]
        api[PaymentController] --> svc[PaymentOrchestrationService<br/>TX-1 / IO / TX-2]
        svc -->|1 read| router[PaymentRouter<br/>STATIC / VANILLA_TS / DISCOUNTED_CTX_TS]
        svc -->|record outcome| cb[PspCircuitBreakers<br/>Resilience4j]
        router -.OPEN? skip.-> cb
        rec[ReconciliationWorker<br/>SKIP LOCKED leases] --> pspc
        svc --> pspc[PspClient]
        wh[WebhookController<br/>HMAC + monotonic] --> db
        svc --> db
        consumer[BanditTelemetryConsumer]
    end

    pspc -->|authorize / inquire / refund| psps[[PSP simulator :8081<br/>PSP_A / PSP_B / PSP_C + /chaos]]
    psps -->|signed webhooks| wh

    db[(PostgreSQL 18<br/>payments, attempts,<br/>outbox insert+delete)] -->|WAL pgoutput| dbz[Debezium Server 3.7.1<br/>outbox EventRouter]
    dbz --> rp[(Redpanda<br/>payment.attempt.telemetry<br/>payment.state.changed)]
    rp --> consumer
    consumer -->|EVALSHA bandit-update.lua| redis[(Redis 7<br/>bandit:ctx / global / vanilla)]
    router -->|EVALSHA bandit-read.lua| redis
    cb -->|HALF_OPEN to CLOSED:<br/>bandit-soften.lua| redis

    orch -->|/actuator/prometheus| prom[Prometheus] --> graf[Grafana]
    orch -->|OTLP traces| jaeger[Jaeger]
```

The checkout path does one Redis read, one or more PSP calls, and short JDBC transactions. Everything else
(learning, publishing, reconciling, refunding) is asynchronous.

## Core invariants

| Invariant | How it holds | Proven by |
|---|---|---|
| One merchant request is at most one payment | `INSERT ... ON CONFLICT DO NOTHING` on `(merchant_id, idempotency_key)`; replays return the stored result | M1 gate: 50 concurrent duplicates give 1 row and 1 PSP call; k6 `contention-idempotency.js` |
| No DB connection is held during PSP IO | TX-1 / IO / TX-2, `open-in-view=false`, reconciler IO outside TX-A/TX-B | M1 Hikari test, M2 gate 3: 0 samples with an active connection |
| Never fail over while money may have moved | 4-way classifier; ambiguous goes to a status inquiry, then `PENDING_RECONCILIATION` | M1 ambiguous-timeout tests, M2 gate 3 |
| A customer is never left charged twice | captures on non-winning attempts trigger exactly one idempotent compensating refund | M2 gate 4 |
| Webhooks never move state backwards | dedup row + monotonic `AttemptRank`, under a payment-then-attempt lock | M2 gate 2 |
| Every committed state change is published, in order, once per commit | transactional outbox in the WAL, streamed by Debezium; the table stays empty | M2 gate 1 |
| Hard declines never penalise a PSP | Lua returns `IGNORED`; breakers ignore `HARD_DECLINE` | M3 gate 1 |
| A BIN-specific brownout does not punish healthy BINs | per-BIN posterior shrunk toward the PSP-wide one | M3 gate 2 |
| A recovered PSP is not starved | read-time decay, 3% exploration floor, HALF_OPEN probes, `HALF_OPEN -> CLOSED` beta softening | M3 gates 2 and 3 |
| Redis trouble never fails a checkout | router falls back to the static order (`reason=fallback`) | `DiscountedContextualRouter` / `VanillaThompsonRouter` |

## Design records

- [ADR 001](docs/adr/001-split-transactions-around-psp-io.md): split every payment attempt into TX-1, IO and TX-2
- [ADR 002](docs/adr/002-cdc-outbox-and-async-reconciliation.md): CDC outbox, lease-based reconciliation,
  monotonic webhooks and split-brain auto-refund
- [ADR 003](docs/adr/003-hierarchical-discounted-bandit-and-circuit-breakers.md): hierarchical discounted
  Thompson Sampling router and programmatic circuit breakers

## Quickstart

```bash
docker compose -f infra/docker-compose.yml up -d --build
```

| What | Where |
|---|---|
| Demo console (web UI) | http://localhost:8090 |
| Orchestrator API | http://localhost:8080 (`/v1/payments`, `/v1/admin/*`, `/actuator/prometheus`) |
| PSP simulator and chaos | http://localhost:8081 (`/chaos/{psp}`) |
| Grafana, "PayMesh overview" | http://localhost:3000 (anonymous viewer) |
| Prometheus | http://localhost:9090 |
| Jaeger traces | http://localhost:16686 |
| Redpanda from the host | `localhost:19092` |

```bash
# a payment
curl -X POST localhost:8080/v1/payments -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' -H 'X-Merchant-Id: m1' \
  -d '{"amountMinor": 49900, "currency": "INR", "cardBin": "411111", "cardToken": "tok_xxx"}'

# routing: inspect, switch live, reset
curl localhost:8080/v1/admin/routing-strategy
curl -X PUT localhost:8080/v1/admin/routing-strategy -H 'Content-Type: application/json' -d '{"strategy":"VANILLA_TS"}'
curl localhost:8080/v1/admin/bandit-state          # posteriors per key + breaker states
curl -X POST localhost:8080/v1/admin/reset-routing-state

# brown out PSP_A for one BIN and watch Grafana's "Traffic share by PSP (BIN 411111)"
curl -X PUT localhost:8081/chaos/PSP_A -H 'Content-Type: application/json' \
  -d '{"binOverrides": {"411111": {"softDeclineRate": 0.55, "baseLatencyMs": 1900}}}'

# the k6 comparison (STATIC vs VANILLA_TS vs DISCOUNTED_CTX_TS), then contention + idempotency
./load-tests/run-comparison.sh
docker run --rm --add-host=host.docker.internal:host-gateway -v "$PWD/load-tests:/scripts" -w /scripts \
  grafana/k6:2.4.0 run -e BASE_URL=http://host.docker.internal:8080 -e PSP_URL=http://host.docker.internal:8081 \
  contention-idempotency.js
```

### Demo console

http://localhost:8090 is a small static page (`infra/web-ui`, served by nginx, no build step) for driving the
stack by hand. nginx proxies `/api/*` to the orchestrator and `/sim/*` to the simulator, so no CORS setup is needed.

- **Checkout**: `POST /v1/payments` with an `Idempotency-Key` (new per payment, or untick to replay the same key and
  see the stored response, or the `409` when the payload changes). Shows the status, attempts and raw response.
- **Traffic burst**: N payments at a chosen concurrency over a list of BINs, with the share of first-choice PSP per BIN.
- **Routing**: view and switch the strategy, and reset routing state (bandit keys and breakers).
- **Circuit breakers** and **bandit state** (posteriors per key), refreshed every 2 s.
- **PSP chaos**: presets or a JSON profile per PSP (`PUT /chaos/{psp}`), clear one PSP, reset all (`DELETE /chaos`),
  and the simulator's counters.

Tests: `./gradlew clean check` (Docker is needed for Testcontainers).

## Benchmarks

All numbers below were **measured**, not estimated. They come from a single cloud dev container (4 vCPU Intel
Xeon @ 2.1GHz, 15 GB RAM) on 2026-12-17. That one box ran everything: PostgreSQL, Redpanda, Debezium Server,
Redis, both services (as host JVMs; Docker image builds are blocked there) and k6 (`grafana/k6:2.4.0`). Treat them
as a lower bound for a laptop, not as capacity numbers. Reproduce with the commands in [Quickstart](#quickstart) and
paste your own results into the placeholder table at the end of this section.

### Brownout comparison: `./load-tests/run-comparison.sh`

Each run is 30 payments/s for 3 stages of 2 minutes (10,801 payments per strategy), starting from a clean
routing state. The traffic mix is 60% BIN 411111 and 40% BIN 424242, with 2% hard declines everywhere. In
**stage 2**, PSP_A browns out for BIN 411111 only (55% soft declines, 1900ms). In **stage 3**, PSP_A is
healthy again.

| Strategy | TPS | S2 BIN 411111 approval | S2 BIN 411111 first-attempt success | S2 BIN 411111 on PSP_A | S2 BIN 424242 on PSP_A | p95 / p99 (whole run) | S2 p99 | S3 BIN 411111 on PSP_A |
|---|---|---|---|---|---|---|---|---|
| `STATIC` | 30.0 | 97.1% | 41.2% | 100% | 100% | 1942 / 1948 ms | 1952 ms | 100% |
| `VANILLA_TS` | 30.0 | 97.9% | 97.6% | 0.5% | **0.6%** | 37.5 / 42.9 ms | 42.5 ms | **0%** |
| `DISCOUNTED_CTX_TS` | 30.0 | **98.4%** | 97.2% | 2.0% | **45.8%** | 38.4 / 45.6 ms | 1912 ms | **0.8%** |

What this shows:

- **`STATIC` keeps sending BIN 411111 to the browned-out PSP.** Failover still rescues most payments (97.1%
  approval), but only 41% succeed on the first try, and p95 jumps to 1.9s for the whole run.
- **Both bandits move BIN 411111 off PSP_A.** First-attempt success stays at about 97% and p95 stays near 38ms.
- **The difference is the collateral damage.** `VANILLA_TS` has no BIN split, so it also abandons PSP_A, the
  cheapest PSP, for the perfectly healthy BIN 424242 (0.6%) and never comes back (0% in stage 3).
  `DISCOUNTED_CTX_TS` keeps BIN 424242 on PSP_A (45.8% in stage 2, 50.3% in stage 3). That is about half, not
  all, because the run starts cold with three equally healthy PSPs, so 424242 is shared across them. The
  Testcontainers gate pre-warms PSP_A, which is why it shows 92–96% there. It pays for its 3%
  exploration with a 1.9s p99 during the brownout.
- **Not a win yet: BIN 411111 did not return to PSP_A within the 2-minute stage 3** (0.8%). Once PSP_A is healthy,
  every PSP approves 100% of non-hard-declined payments. The busy PSPs build up far more decayed evidence
  (about `Beta(858, 1)`) than PSP_A gets from exploration alone (about `Beta(17, 1)`), and PSP_A's latency EMA
  still carries the brownout. ADR 003 works through the math and the levers that would fix it.

With a strong history on PSP_A, the speed difference is larger. In Testcontainers gate M3-2 (500 prior
observations per BIN), BIN 411111 left PSP_A after **29–32 payments under `DISCOUNTED_CTX_TS` vs 103 to never (>150) under
`VANILLA_TS`** across 5 runs.

### Contention and idempotency: `load-tests/contention-idempotency.js`

| Run | Steady load | Payments | p50 / p95 / p99 | 5xx | Idempotency |
|---|---|---|---|---|---|
| default | 100/s for 120s | 12,001 (100.0 TPS) | 30 / 35.5 / 46.2 ms | 0 | 50 VUs racing 5 keys, then 28,979 replays: same paymentId every time, exactly 5 PSP authorize calls |
| `RATE=250 DURATION=60s` | 250/s for 60s | 15,000 (250.0 TPS) | n/a / 48.4 / 62.2 ms | 0 | 30,494 replays, same result |

These are offered-load runs (constant arrival rate), so the orchestrator kept up with 250/s on this box without
errors. They are not a measurement of its ceiling.

### Testcontainers gate measurements (`./gradlew check`)

| Gate | Measured |
|---|---|
| M2-3 reconciler | 0 of 52 samples with an active Hikari connection during 20 concurrent in-flight inquiries |
| M3-1 | 100 hard declines → 100 ignored by the bandit, breaker CLOSED with 0 failed calls |
| M3-2 | Across 5 runs: BIN 411111 off PSP_A after 29–32 (`DISCOUNTED_CTX_TS`) vs 103 to never >150 (`VANILLA_TS`) payments. 424242 on PSP_A 92–96% vs 18–40%. 411111 back on PSP_A from 0–5% to 20–25% after healing (3s decay unit) |
| M3-3 | Breaker OPEN after 13 payments, 16/16 payments skip PSP_A while OPEN, PSP_A global beta 14.6 → 6.8 (decay + halving by the recovery hook), PSP_A wins 38/40 afterwards |

### Your machine (placeholder: fill in from your own run)

```bash
docker compose -f infra/docker-compose.yml up -d --build
./load-tests/run-comparison.sh
docker run --rm --add-host=host.docker.internal:host-gateway -v "$PWD/load-tests:/scripts" -w /scripts \
  grafana/k6:2.4.0 run -e BASE_URL=http://host.docker.internal:8080 -e PSP_URL=http://host.docker.internal:8081 \
  contention-idempotency.js
```

| Strategy | TPS | S2 411111 approval | S2 411111 first-attempt | p95 / p99 | S3 411111 on PSP_A |
|---|---|---|---|---|---|
| `STATIC` | _paste_ | _paste_ | _paste_ | _paste_ | _paste_ |
| `VANILLA_TS` | _paste_ | _paste_ | _paste_ | _paste_ | _paste_ |
| `DISCOUNTED_CTX_TS` | _paste_ | _paste_ | _paste_ | _paste_ | _paste_ |

_Machine:_ _paste CPU / RAM / OS_. _Grafana screenshot of the run:_ _add `docs/img/grafana-brownout.png`_.

## Stack (versions verified 2026-12-14 to 2026-12-17)

| Component | Version |
|---|---|
| Java | 25 (Gradle toolchain) |
| Spring Boot | 4.2.0 (Spring Framework 7.1.0, Hibernate 7.4, Jackson 3.1), virtual threads on |
| PostgreSQL | `postgres:18-alpine`, `wal_level=logical` |
| Flyway / Testcontainers | 12.11.0 / 2.0.5 (Boot-managed) |
| Debezium Server | `quay.io/debezium/server:3.7.1.Final` (`pgoutput`, outbox `EventRouter`) |
| Redpanda | `redpandadata/redpanda:v26.3.2` (Spring Kafka 4.4 client) |
| Redis | `redis:7-alpine`, Spring Data Redis (Lettuce), Lua scripts in `orchestrator/src/main/resources/redis/` |
| Resilience4j | `resilience4j-circuitbreaker` + `resilience4j-micrometer` 2.4.0, programmatic (no starter, no AOP) |
| Observability | Micrometer + `prom/prometheus:v3.17.0` + `grafana/grafana:13.4.0`; OpenTelemetry to Jaeger `2.14.0` |
| Load tests | `grafana/k6:2.4.0` |
| Demo console | `nginx:1.30-alpine` serving plain HTML/JS (`infra/web-ui`) |
| Gradle | 9.9.4 wrapper, Kotlin DSL |

## Modules

```
orchestrator/        :8080  Spring Boot service
  api/               payments, webhooks (HMAC-SHA256), admin (routing strategy, bandit state, reset)
  core/              PaymentOrchestrationService, PaymentTxHelper (TX-1 / TX-2), OutcomeClassifier,
                     SettlementRules, AttemptRank, PaymentEvents
  core/webhook/      WebhookTxHelper: dedup + monotonic apply in one transaction
  routing/           PaymentRouter, StaticPriorityRouter, VanillaThompsonRouter, DiscountedContextualRouter
  routing/bandit/    BanditStore (Lua), BanditMath, BetaSampler (Marsaglia-Tsang), BanditTelemetryConsumer
  resilience/        PspCircuitBreakers (one Resilience4j breaker per PSP + recovery hook)
  metrics/           PaymeshMetrics (low-cardinality business counters)
  reconciliation/    ReconciliationWorker, CompensatingRefundService, RefundRetrySweeper
  messaging/         PaymentEventsConsumer (audit), TraceparentSupport, DebeziumHeaderInterceptor
  psp/               PspClient (500ms connect, 2000ms read, 800ms inquiry)
  resources/         db/migration V1, V2; redis/bandit-update.lua, bandit-read.lua, bandit-soften.lua
psp-simulator/       :8081  PSP_A / PSP_B / PSP_C with /chaos fault injection and signed webhooks
infra/web-ui/        :8090  demo console (static page + nginx proxy to both services)
infra/               docker-compose.yml, debezium/, prometheus/, grafana/ (provisioning + dashboard JSON)
load-tests/          k6 scripts + run-comparison.sh
docs/adr/            ADR 001-003
```

## Routing (Milestone 3)

Full rationale in [ADR 003](docs/adr/003-hierarchical-discounted-bandit-and-circuit-breakers.md).

| Mode | Picks |
|---|---|
| `STATIC` | PSP_A, then PSP_B, then PSP_C |
| `VANILLA_TS` | highest draw from `Beta(alpha, beta)` of `bandit:vanilla:{psp}` (never decayed, no BIN split): the textbook baseline |
| `DISCOUNTED_CTX_TS` (default) | skip OPEN breakers (HALF_OPEN probes first), explore 3%, otherwise the highest `U = p - 0.15*min(1, ema/3000) - 0.05*fee`, with `p ~ Beta(shrunk ctx/global posterior)` |

The bandit learns only from `payment.attempt.telemetry` (Debezium → Redpanda → `BanditTelemetryConsumer` →
`bandit-update.lua`):

- The update is atomic.
- It is deduplicated per attempt.
- Hard declines are ignored.
- Contextual and global keys decay by `0.90^(dt/10s)`.

The breakers record every classified outcome except hard declines, and treat calls of 1500ms or more as slow.
When a breaker goes from `HALF_OPEN` to `CLOSED`, it halves `beta` on that PSP's Redis keys.

Metrics on `/actuator/prometheus`:

- `paymesh_payments_total{status,strategy}`
- `paymesh_attempt_outcomes_total{psp,outcome,card_bin}`
- `paymesh_router_selections_total{psp,strategy,card_bin,reason}`
- `paymesh_bandit_updates_total{result}`, `paymesh_bandit_soften_total{psp,result}`
- `resilience4j_circuitbreaker_*`, `hikaricp_connections_*`
- `http_server_requests_seconds_bucket` (histograms, for p50/p95/p99)

`card_bin` is limited to `paymesh.bandit.metric-card-bins` (default 411111, 424242, 555555); any other BIN is
reported as `other`.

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

## Milestone 3 gates (`orchestrator/src/test/java/com/paymesh/m3`)

These run on the Milestone 2 network (PostgreSQL 18, Redpanda, Debezium Server) plus Redis 7. The bandit learns
only from real telemetry through Debezium. Time scales are shrunk so the suite runs in about 2 minutes: a 3s decay
unit instead of 10s, and a 2s open-state wait instead of 10s.

| Gate | Test | Asserts |
|---|---|---|
| 1 Hard-decline isolation | `HardDeclineIsolationIT` | 100 PSP_A hard declines: 100 `IGNORED`, ctx/global/vanilla hashes unchanged, breaker `CLOSED` with 0 failed and 0 slow calls. `bandit-update.lua` matches `BanditMath` to 1e-9 on a fixed event sequence, and a redelivered attempt is `DUPLICATE` |
| 2 BIN brownout | `BanditBrownoutRecoveryIT` | Starting from 500 healthy observations per BIN on PSP_A, a BIN 411111 brownout (55% soft declines, 1900ms) moves 411111 off PSP_A in at most half the payments `VANILLA_TS` needs. BIN 424242 stays at least 70% on PSP_A. After healing, PSP_A's 411111 share at least doubles and reaches 20% or more |
| 3 Breaker recovery | `CircuitBreakerRecoveryHookIT` | Sustained 503s open PSP_A's breaker; while OPEN no first attempt goes to PSP_A; HALF_OPEN probes close it; the hook halves global and contextual `beta` (exact math checked separately); PSP_A gets at least 20 of the next 40 payments |
| 4 Admin toggle | `AdminStrategyToggleIT` | Live switching among the 3 strategies, `payments.routing_strategy` per payment, `400` on an unknown strategy, `bandit-state` contents, and reset clears `bandit:*` and closes breakers |

Unit tests:

- `BetaSamplerTest`: Beta moments within 2-3% over 200k draws, shapes from 0.3 to 250, deterministic seeds.
- `BanditMathTest`: decay, half-life, floor, EMA, shrinkage weights and utility ordering.
- `DiscountedContextualRouterTest`: contextual vs global, the exploration rate, OPEN/HALF_OPEN handling, the
  all-OPEN fallback, read-time decay, hard declines and slow calls.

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

## CI

`.github/workflows/ci.yml` runs on every push and pull request:

- `./gradlew clean check` on Java 25 (Temurin), covering the M1, M2 and M3 suites and pre-pulling the
  Testcontainers images.
- A `docker build` of both images (`orchestrator`, `psp-simulator`).

## Notes

- `spring.jpa.open-in-view=false` is load-bearing. With it on, the Hikari test fails (20 of 40 requests
  get HTTP 500 from pool exhaustion), which is the negative control for the split-transaction design.
- The schema has no request-hash column, so payload mismatch compares the stored amount, currency, BIN and token.
- If Docker Hub rate-limits image pulls, pre-pull `postgres:18-alpine` / `redpandadata/redpanda:v26.3.2` from a mirror
  and `docker tag` them.
- Override the Debezium image for tests with `-Dpaymesh.debezium.image=...`. If quay.io is unreachable, you can build
  an equivalent image from `io.debezium:debezium-server-dist:3.7.1.Final` on Maven Central.
