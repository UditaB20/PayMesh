-- PayMesh V2: CDC heartbeat, split-brain refund guard, webhook audit, reconciliation lookups.
-- V1 is never edited; everything here is additive.

-- 1. Debezium heartbeat target. Debezium upserts this row every heartbeat.interval.ms, which produces
--    WAL inside its publication-independent slot and lets the confirmed LSN advance during idle periods,
--    so max_slot_wal_keep_size is never approached by a quiet but healthy connector.
CREATE TABLE debezium_heartbeat (
    id INT PRIMARY KEY,
    ts TIMESTAMPTZ NOT NULL
);
INSERT INTO debezium_heartbeat (id, ts) VALUES (1, now());

-- 2. Compensating refunds: at most one refund per duplicate attempt, ever. Concurrent late webhooks
--    and reconciler ticks race on this constraint; only the INSERT winner calls the PSP.
ALTER TABLE compensating_refunds
    ADD COLUMN refund_reference VARCHAR(128),
    ADD COLUMN updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN reason           VARCHAR(32)  NOT NULL DEFAULT 'SPLIT_BRAIN', -- SPLIT_BRAIN | ORPHAN_CAPTURE
    ADD COLUMN retry_count      INT          NOT NULL DEFAULT 0,
    ADD COLUMN next_retry_at    TIMESTAMPTZ,
    ADD CONSTRAINT uq_refund_duplicate_attempt UNIQUE (duplicate_attempt_id);

-- Powers the refund retry sweeper (REQUESTED rows left by a crash, FAILED rows awaiting retry).
CREATE INDEX idx_refunds_retry
    ON compensating_refunds (next_retry_at)
    WHERE status IN ('REQUESTED', 'FAILED');
CREATE INDEX idx_refunds_payment ON compensating_refunds (payment_id);

-- 3. Webhook audit: what the processor did with each (deduplicated) event.
--    APPLIED | IGNORED_REGRESSION | IGNORED_SAME_RANK | UNKNOWN_ATTEMPT | REFUND_TRIGGERED
ALTER TABLE processed_webhooks ADD COLUMN disposition VARCHAR(32);
CREATE INDEX idx_webhooks_attempt ON processed_webhooks (payment_attempt_id);

-- 4. Attempt lookups by parent payment (webhook/reconciler settlement, refund bookkeeping).
--    Lookups by psp_attempt_key already use V1's UNIQUE index.
CREATE INDEX idx_attempts_payment ON payment_attempts (payment_id);
