-- PayMesh V1 schema. All monetary values are BIGINT minor units (paise/cents). Never floating point.

-- 1. Merchant-facing aggregate (one row per logical payment)
CREATE TABLE payments (
    id                      UUID PRIMARY KEY,
    merchant_id             VARCHAR(64)  NOT NULL,
    merchant_idempotency_key VARCHAR(128) NOT NULL,
    amount_minor            BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency                CHAR(3)      NOT NULL,
    card_bin                CHAR(6)      NOT NULL,
    card_token              VARCHAR(128) NOT NULL,
    status                  VARCHAR(32)  NOT NULL,
    winning_attempt_id      UUID,
    routing_strategy        VARCHAR(32)  NOT NULL, -- STATIC | VANILLA_TS | DISCOUNTED_CTX_TS
    version                 BIGINT       NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_merchant_idempotency UNIQUE (merchant_id, merchant_idempotency_key)
);

-- 2. Append-only execution attempts (1..N per payment)
CREATE TABLE payment_attempts (
    id                  UUID PRIMARY KEY,
    payment_id          UUID         NOT NULL REFERENCES payments(id),
    attempt_number      INT          NOT NULL,
    psp_id              VARCHAR(32)  NOT NULL, -- PSP_A | PSP_B | PSP_C
    psp_attempt_key     VARCHAR(128) NOT NULL UNIQUE,
    psp_transaction_id  VARCHAR(128),
    status              VARCHAR(32)  NOT NULL, -- CREATED | IN_FLIGHT | SUCCEEDED | HARD_DECLINED | FAILED_RETRYABLE | ATTEMPT_UNKNOWN | VOIDED | REFUNDED
    outcome_category    VARCHAR(32),
    decline_code        VARCHAR(64),
    latency_ms          INT,
    next_reconcile_at   TIMESTAMPTZ,
    reconcile_retries   INT          NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_payment_attempt_num UNIQUE (payment_id, attempt_number)
);

-- Index powering the SKIP LOCKED reconciliation worker
CREATE INDEX idx_attempts_reconcile
    ON payment_attempts (next_reconcile_at)
    WHERE status = 'ATTEMPT_UNKNOWN';

-- 3. Zero-bloat transactional outbox (insert + immediate delete in same TX)
CREATE TABLE outbox_events (
    id              UUID PRIMARY KEY,
    aggregatetype   VARCHAR(64)  NOT NULL, -- Routed to topic: paymesh.<aggregatetype>
    aggregateid     VARCHAR(128) NOT NULL, -- Kafka partition key (payment_id)
    type            VARCHAR(64)  NOT NULL,
    traceparent     VARCHAR(128),          -- W3C trace context header
    payload         JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- 4. Webhook deduplication & out-of-order tracking
CREATE TABLE processed_webhooks (
    psp_id            VARCHAR(32)  NOT NULL,
    provider_event_id VARCHAR(128) NOT NULL,
    payment_attempt_id UUID,
    event_type        VARCHAR(64)  NOT NULL,
    event_timestamp   TIMESTAMPTZ  NOT NULL,
    received_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (psp_id, provider_event_id)
);

-- 5. Compensating refund audit trail (proves safety net under extreme split-brain)
CREATE TABLE compensating_refunds (
    id                  UUID PRIMARY KEY,
    payment_id          UUID        NOT NULL REFERENCES payments(id),
    duplicate_attempt_id UUID       NOT NULL REFERENCES payment_attempts(id),
    psp_id              VARCHAR(32) NOT NULL,
    amount_minor        BIGINT      NOT NULL,
    status              VARCHAR(32) NOT NULL, -- REQUESTED | COMPLETED | FAILED
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
