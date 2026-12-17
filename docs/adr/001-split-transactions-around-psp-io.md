# ADR 001: Split every payment attempt into TX-1, IO and TX-2

**Status:** Accepted (Milestone 1)

## Context

A PSP call can take up to the 2000ms read timeout, plus an 800ms status inquiry. If a database transaction
(or a JPA open-session-in-view) stayed open across that call, every in-flight payment would pin a HikariCP
connection. Virtual threads make blocked request threads cheap, but they do not make connections cheaper:
with a 10-connection pool, the 11th concurrent payment would queue for a connection and time out.

## Decision

1. `PaymentTxHelper` owns every transaction. Each method is one short JDBC-only transaction.
2. `PaymentOrchestrationService` is not `@Transactional`. It calls TX-1 (`reservePayment` /
   `reserveNextAttempt`), then the PSP through `PspClient` with no transaction, then TX-2
   (`finalizeSucceeded`, `finalizeHardDecline`, `markRetryable`, `markUnknown`, `escalateToReconciliation`).
3. `spring.jpa.open-in-view=false`, so no connection is bound to the HTTP request.
4. The attempt is committed as `ATTEMPT_UNKNOWN` *before* the status inquiry runs, so a crash between the
   two still leaves a row the reconciliation worker (Milestone 2) can settle.
5. Idempotent creation uses `INSERT ... ON CONFLICT (merchant_id, merchant_idempotency_key) DO NOTHING`.
   Concurrent duplicates block on the unique index until the winner commits, then read its row; they never
   reach a PSP.

## Consequences

- `PaymentInvariantsIT.hikariStaysFlatDuringPspStall` runs 40 concurrent payments (4x the pool) through
  a 1.8s PSP stall and asserts 0 active connections and 0 waiting threads mid-stall.
- As a negative control, the same test with `SPRING_JPA_OPEN_IN_VIEW=true` fails: 20 of 40 requests get
  HTTP 500 because the pool is exhausted.
- A payment's state changes over several commits, so readers can observe `PROCESSING` mid-flight;
  duplicate requests in that window get `202 Accepted`.
