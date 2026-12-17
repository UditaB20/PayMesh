package com.paymesh.persistence;

import java.time.Instant;
import java.util.UUID;

import com.paymesh.core.PaymentStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * Merchant-facing payment aggregate. Rows are created by an {@code INSERT ... ON CONFLICT DO NOTHING}
 * (see {@link PaymentRepository#insertIfAbsent}); all later changes go through JPA with optimistic
 * locking on {@code version}.
 */
@Entity
@Table(name = "payments")
public class Payment {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false, updatable = false)
    private String merchantId;

    @Column(name = "merchant_idempotency_key", nullable = false, updatable = false)
    private String merchantIdempotencyKey;

    @Column(name = "amount_minor", nullable = false, updatable = false)
    private long amountMinor;

    @Column(nullable = false, updatable = false, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "card_bin", nullable = false, updatable = false, columnDefinition = "char(6)")
    private String cardBin;

    @Column(name = "card_token", nullable = false, updatable = false)
    private String cardToken;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;

    @Column(name = "winning_attempt_id")
    private UUID winningAttemptId;

    @Column(name = "routing_strategy", nullable = false, updatable = false)
    private String routingStrategy;

    @Version
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Payment() {
    }

    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public String getMerchantId() { return merchantId; }
    public String getMerchantIdempotencyKey() { return merchantIdempotencyKey; }
    public long getAmountMinor() { return amountMinor; }
    public String getCurrency() { return currency; }
    public String getCardBin() { return cardBin; }
    public String getCardToken() { return cardToken; }
    public PaymentStatus getStatus() { return status; }
    public UUID getWinningAttemptId() { return winningAttemptId; }
    public String getRoutingStrategy() { return routingStrategy; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setStatus(PaymentStatus status) { this.status = status; }
    public void setWinningAttemptId(UUID winningAttemptId) { this.winningAttemptId = winningAttemptId; }
}
