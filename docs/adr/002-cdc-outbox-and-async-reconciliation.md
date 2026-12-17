# ADR 002: CDC outbox, lease-based reconciliation, monotonic webhooks and split-brain auto-refund

**Status:** Accepted (Milestone 2)

## Context

Milestone 1 made every payment attempt safe on the request path: TX-1, PSP IO with no connection held, TX-2,
and `ATTEMPT_UNKNOWN` committed before the single status inquiry. Three gaps were left open on purpose:

1. Events were written to `outbox_events` (insert + delete in TX-2), but nothing published them.
2. Payments parked in `PENDING_RECONCILIATION` stayed there forever.
3. PSPs report outcomes asynchronously, and their webhooks arrive late, duplicated and out of order. A
   "lost" request that the PSP actually processed later can leave the customer charged on two PSPs.

## Decision 1: Debezium tails the WAL instead of a polling publisher

`OutboxWriter` keeps inserting and deleting each event in the business transaction. PostgreSQL writes the
INSERT to the WAL, and Debezium Server (`pgoutput`, `table.include.list=public.outbox_events`) streams it into
Redpanda through the outbox `EventRouter`: topic `paymesh.<aggregatetype>`, key `aggregateid` (payment id),
`eventType` and `traceparent` as headers, payload expanded as plain JSON.

Why this beats a polling publisher:

- **No second write path.** A poller must `SELECT ... FOR UPDATE SKIP LOCKED`, publish, then `UPDATE`/`DELETE`
  rows, which is a second transaction per event and a dual write between Kafka and Postgres. The WAL already
  is the ordered, durable log of committed transactions, so Debezium publishes exactly what committed, in
  commit order, and never an event from a rolled-back transaction.
- **The table never grows.** Insert + delete in one TX means zero live rows, so there is no vacuum pressure,
  no index bloat and no "processed" flag to scan. The gate asserts `outbox_events` count stays 0.
- **Latency is push, not poll.** Events arrive in milliseconds instead of on a polling interval.
- **Deletes don't leak.** The EventRouter drops the outbox DELETE, and `tombstones.on.delete=false` stops the
  connector from emitting tombstones. Gate 1 checks that no null-value record reaches any CDC topic.

Wire format choices: `debezium.format.key=simplestring`, so the key is the bare payment id, and
`debezium.format.header=json` with `schemas.enable=false`. With schemas on (the default), every header is
wrapped in a `{"schema":...,"payload":...}` envelope. Debezium Server 3.7.1 has no plain-string header
format (3.8 adds one), so string headers arrive JSON-quoted (`"00-...-01"`). The orchestrator's
`DebeziumHeaderInterceptor` is a Kafka `ConsumerInterceptor` that runs inside `poll()`, before Spring
Kafka's observation reads the headers. It unquotes `traceparent`, `eventType` and `id`, so W3C extraction
works. The official image attaches the OpenTelemetry Java agent (`OTEL_ENABLED=true`), and its Kafka
producer instrumentation overwrites `traceparent` with a new trace. Compose and Testcontainers set
`OTEL_ENABLED=false` for Debezium Server. We checked both behaviours by hand against the 3.7.1.Final and 3.8.0.Final distributions.

Delivery is at-least-once (Debezium resumes from its last flushed offset after a crash). Consumers
deduplicate by the `id` header, which is the outbox row id.

## Decision 2: WAL disk safety with `max_slot_wal_keep_size` and a heartbeat

A logical replication slot pins WAL until its consumer confirms it. Two things can make that unbounded:

- **A stalled or dead connector.** PostgreSQL runs with `max_slot_wal_keep_size=2GB`, so a slot can pin at
  most 2 GB. Past that, PostgreSQL invalidates the slot (`wal_status = lost`) instead of filling the disk.
  Debezium must then be re-snapshotted. For an outbox that is always empty, `snapshot.mode=no_data` makes
  that cheap. The trade-off is explicit: we lose unpublished events rather than the primary database.
- **A healthy connector on a quiet table.** If `outbox_events` sees no writes while other tables do, the
  slot's confirmed LSN never moves and WAL piles up. Debezium's heartbeat
  (`heartbeat.interval.ms=10000`) runs `INSERT INTO debezium_heartbeat ... ON CONFLICT DO UPDATE` every 10 s.
  That gives the connector a fresh position to confirm, so the slot advances during idle periods. Gate 1
  checks that the heartbeat row keeps moving and the slot stays `active` with `wal_status` `reserved`/`extended`.

## Decision 3: Lease-based `SKIP LOCKED` reconciler with no HTTP inside a transaction

The obvious query, `SELECT ... FOR UPDATE SKIP LOCKED` followed by the PSP call, would hold a row lock and a
pooled connection for up to the 800 ms inquiry timeout per batch. That is the Milestone 1 bug in another place.
Instead each tick runs three phases:

1. **TX-A `claimBatch` (a few ms):** one statement that locks up to 50 due `ATTEMPT_UNKNOWN` rows with
   `FOR UPDATE SKIP LOCKED` and moves `next_reconcile_at` 30 s into the future (the lease), then commits.
   Concurrent workers skip locked rows and, after commit, no longer see leased rows as due.
2. **IO, no transaction:** one status inquiry per claimed attempt, in parallel on virtual threads.
3. **TX-B `applyReconciliationResult` (a few ms, per attempt):** lock payment, then attempt. The result is
   applied only if the attempt is still `ATTEMPT_UNKNOWN` **and** still carries the exact lease timestamp
   TX-A wrote. That timestamp acts as a fencing token: if a webhook settled the attempt, or this worker
   stalled past its lease and another one re-claimed it, the stale result is dropped.

Outcomes: `CAPTURED` goes through the settlement rules (Decision 5). `HARD_DECLINED` and `FAILED`/`NOT_FOUND`
finalize the parked payment as `DECLINED`/`FAILED`; there is no asynchronous failover in M2. `UNKNOWN`
increments `reconcile_retries` and backs off `5s, 15s, 45s, 120s, 300s`. After that the attempt is
**RECONCILE_EXHAUSTED**: `next_reconcile_at = NULL` takes it out of the poll index, it stays
`ATTEMPT_UNKNOWN` so a late webhook can still settle it, `paymesh_reconcile_exhausted_total` increments, and
a `ReconcileExhausted` event is published for an operator.

A crashed worker needs no cleanup, because its lease simply expires. Gate 3 samples HikariCP during 20
concurrent slow inquiries and sees no active connection. The same test fails (49 of 49 samples busy) when
the worker is made `@Transactional`.

## Decision 4: Idempotent, monotonic webhooks

`POST /v1/webhooks/{pspId}`:

1. **Authenticity first.** HMAC-SHA256 of the raw body with the PSP's shared secret, compared with
   `MessageDigest.isEqual` (constant time). A missing, malformed or wrong signature, or an unknown PSP, gets
   `401` before any JSON parsing or database access.
2. **Dedup and effect in one transaction.** `INSERT INTO processed_webhooks ... ON CONFLICT (psp_id,
   provider_event_id) DO NOTHING`; a concurrent duplicate blocks on the primary key and then does nothing.
   Because the dedup row and the state change commit together, an event can never be marked processed
   without its effect.
3. **Monotonic rank.** `CREATED=1 < IN_FLIGHT=ATTEMPT_UNKNOWN=2 < AUTHORIZED=3 <
   SUCCEEDED=HARD_DECLINED=FAILED_RETRYABLE=4 < VOIDED=REFUNDED=5`. An event is applied only if it moves the
   attempt strictly up. There is one deliberate exception: a confirmed capture overrides a negative rank-4
   classification, because money moved and the refund net must see it. Anything else is recorded with
   disposition `IGNORED_REGRESSION` / `IGNORED_SAME_RANK` and answered `200`, so the PSP stops retrying.
4. **Serialization.** Every state-changing transaction (request-thread TX-2, webhook, reconciler TX-B,
   refund TX-2) takes `SELECT ... FOR UPDATE` on the parent `payments` row first, then on the attempt row. The
   fixed order means no deadlocks. The attempt must not be loaded into the JPA persistence context before
   its lock, which is why the webhook looks it up with a plain JDBC projection. Gate 2 caught exactly that lost
   update (a stale pre-lock snapshot overwrote a newer `SUCCEEDED`) by checking each attempt's full
   telemetry history on Redpanda, not just its final state.

## Decision 5: Split-brain auto-refund closes the double-charge gap

M1 only fails over when the PSP *says* it did not charge. PSPs can still be wrong: a request reported
lost (`NOT_FOUND`) can be processed later. One function, `SettlementRules.confirmCapture`, decides what a
confirmed capture means, and all three paths use it: the request thread, the webhook processor and the reconciler.

- Payment open with no winner: this attempt wins and the payment becomes `SUCCEEDED`.
- Payment `SUCCEEDED` with a **different** winner: **split brain**. Refund this attempt.
- Payment `FAILED`/`DECLINED` (the merchant was already told no): **orphan capture**. Refund it too.

The refund runs in three steps, with no HTTP inside a transaction:

1. **TX-1**, inside the detecting transaction:
   `INSERT INTO compensating_refunds ... ON CONFLICT (duplicate_attempt_id) DO NOTHING` (unique since V2).
   Only the transaction that wins this insert proceeds. Concurrent late webhooks, their duplicates and
   reconciler ticks all lose the race.
2. **IO** after commit: `POST /psp/{pspId}/refunds` with `Idempotency-Key: refund:<duplicate_attempt_id>`.
3. **TX-2:** the refund becomes `COMPLETED` with `refund_reference`, the attempt becomes `REFUNDED`, a
   `CompensatingRefundCompleted` event is published, and `paymesh_split_brain_refunds_total` increments after
   commit. A refund that fails becomes `FAILED` with backoff. A sweeper uses the same lease pattern to retry
   `FAILED` rows and `REQUESTED` rows orphaned by a crash. The stable idempotency key makes every retry safe.

Because the request thread uses the same rules, the race in the other direction is covered too. If a late
webhook makes attempt 1 the winner while attempt 2 is still in flight, attempt 2's TX-2 finds the existing
winner and refunds attempt 2 instead of overwriting `winning_attempt_id`. Gate 4 runs the race with a
ghost capture on PSP_A, failover to PSP_B, then a late `CAPTURED` delivered twice concurrently plus a
redelivery. It ends with exactly one `COMPLETED` refund row, one refund on PSP_A, net charges of 1, and the
counter at 1.

## Decision 6: One trace from HTTP to consumer

Spring Boot 4.2's `spring-boot-starter-opentelemetry` provides the Micrometer Tracing OTel bridge and an OTLP
exporter, enabled only when `MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` is set, as in compose with
Jaeger. `OutboxWriter` stores the active span as a W3C `traceparent`. Debezium copies it into the Kafka
header, and Spring Kafka's listener observation (`spring.kafka.listener.observation-enabled=true`) continues
it, so the consumer span's traceId equals the `POST /v1/payments` request's traceId. Gate 5 asserts this.
Against the compose stack, Jaeger shows the HTTP server span, the PSP client span and both consumer spans in
one trace.

## Consequences

- Five more moving parts in compose (Redpanda, Debezium Server, Jaeger) and in the test harness, which
  starts them once per JVM and shares one Spring context across the M2 suites.
- Consumers must tolerate at-least-once delivery and dedupe on the `id` header.
- Exhausted reconciliations and orphan captures need an operator; both emit an event and a metric.
- Not in M2: asynchronous failover of a parked payment to another PSP, Redis, the bandit router,
  circuit breakers and load tests (Milestone 3).
