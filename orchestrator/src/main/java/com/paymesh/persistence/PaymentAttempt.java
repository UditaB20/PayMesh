package com.paymesh.persistence;

import java.time.Instant;
import java.util.UUID;

import com.paymesh.core.AttemptStatus;
import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

/** One execution attempt against one PSP. Append-only per payment; status moves forward only. */
@Entity
@Table(name = "payment_attempts")
public class PaymentAttempt {

    @Id
    private UUID id;

    @Column(name = "payment_id", nullable = false, updatable = false)
    private UUID paymentId;

    @Column(name = "attempt_number", nullable = false, updatable = false)
    private int attemptNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "psp_id", nullable = false, updatable = false)
    private PspId pspId;

    @Column(name = "psp_attempt_key", nullable = false, updatable = false)
    private String pspAttemptKey;

    @Column(name = "psp_transaction_id")
    private String pspTransactionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AttemptStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome_category")
    private OutcomeCategory outcomeCategory;

    @Column(name = "decline_code")
    private String declineCode;

    @Column(name = "latency_ms")
    private Integer latencyMs;

    @Column(name = "next_reconcile_at")
    private Instant nextReconcileAt;

    @Column(name = "reconcile_retries", nullable = false)
    private int reconcileRetries;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentAttempt() {
    }

    public static PaymentAttempt inFlight(UUID paymentId, int attemptNumber, PspId pspId, String pspAttemptKey) {
        PaymentAttempt a = new PaymentAttempt();
        a.id = UUID.randomUUID();
        a.paymentId = paymentId;
        a.attemptNumber = attemptNumber;
        a.pspId = pspId;
        a.pspAttemptKey = pspAttemptKey;
        a.status = AttemptStatus.IN_FLIGHT;
        a.createdAt = Instant.now();
        a.updatedAt = a.createdAt;
        return a;
    }

    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getPaymentId() { return paymentId; }
    public int getAttemptNumber() { return attemptNumber; }
    public PspId getPspId() { return pspId; }
    public String getPspAttemptKey() { return pspAttemptKey; }
    public String getPspTransactionId() { return pspTransactionId; }
    public AttemptStatus getStatus() { return status; }
    public OutcomeCategory getOutcomeCategory() { return outcomeCategory; }
    public String getDeclineCode() { return declineCode; }
    public Integer getLatencyMs() { return latencyMs; }
    public Instant getNextReconcileAt() { return nextReconcileAt; }
    public int getReconcileRetries() { return reconcileRetries; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setStatus(AttemptStatus status) { this.status = status; }
    public void setOutcomeCategory(OutcomeCategory outcomeCategory) { this.outcomeCategory = outcomeCategory; }
    public void setDeclineCode(String declineCode) { this.declineCode = declineCode; }
    public void setLatencyMs(Integer latencyMs) { this.latencyMs = latencyMs; }
    public void setNextReconcileAt(Instant nextReconcileAt) { this.nextReconcileAt = nextReconcileAt; }
    public void setReconcileRetries(int reconcileRetries) { this.reconcileRetries = reconcileRetries; }

    public void setPspTransactionId(String pspTransactionId) {
        if (pspTransactionId != null) {
            this.pspTransactionId = pspTransactionId;
        }
    }
}
