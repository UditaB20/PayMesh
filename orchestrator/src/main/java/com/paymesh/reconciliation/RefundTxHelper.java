package com.paymesh.reconciliation;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.paymesh.core.AttemptRank;
import com.paymesh.core.AttemptStatus;
import com.paymesh.core.PaymentEvents;
import com.paymesh.core.RefundTicket;
import com.paymesh.persistence.Payment;
import com.paymesh.persistence.PaymentAttempt;
import com.paymesh.persistence.PaymentAttemptRepository;
import com.paymesh.persistence.PaymentRepository;
import com.paymesh.psp.PspId;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Short transactions of the compensating refund flow. No IO other than JDBC. */
@Component
public class RefundTxHelper {

    static final String REFUNDS_COUNTER = "paymesh_split_brain_refunds";

    private final PaymentRepository payments;
    private final PaymentAttemptRepository attempts;
    private final PaymentEvents events;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;
    private final List<Duration> backoff;
    private final Duration lease;

    public RefundTxHelper(PaymentRepository payments, PaymentAttemptRepository attempts, PaymentEvents events,
                          JdbcClient jdbc, MeterRegistry meters,
                          @Value("${paymesh.refunds.backoff:5s,15s,45s,120s,300s}") List<Duration> backoff,
                          @Value("${paymesh.refunds.lease:30s}") Duration lease) {
        this.payments = payments;
        this.attempts = attempts;
        this.events = events;
        this.jdbc = jdbc;
        this.meters = meters;
        this.backoff = List.copyOf(backoff);
        this.lease = lease;
    }

    /**
     * TX-2 (success): refund COMPLETED, duplicate attempt REFUNDED, outbox event, and exactly one
     * increment of {@code paymesh_split_brain_refunds_total} per duplicate attempt (only the transaction
     * that flips the row from REQUESTED/FAILED to COMPLETED counts, and only after it commits).
     */
    @Transactional
    public boolean complete(RefundTicket ticket, String refundReference) {
        Payment payment = payments.lockById(ticket.paymentId()).orElseThrow();
        PaymentAttempt attempt = attempts.lockById(ticket.duplicateAttemptId()).orElseThrow();
        int updated = jdbc.sql("""
                        UPDATE compensating_refunds
                           SET status = 'COMPLETED', refund_reference = :ref, next_retry_at = NULL, updated_at = now()
                         WHERE id = :id AND status IN ('REQUESTED', 'FAILED')""")
                .param("ref", refundReference)
                .param("id", ticket.refundId())
                .update();
        if (updated == 0) {
            return false; // a concurrent retry already completed it
        }
        if (AttemptRank.canTransition(attempt.getStatus(), AttemptStatus.REFUNDED)) {
            attempt.setStatus(AttemptStatus.REFUNDED);
            attempt.setNextReconcileAt(null);
            events.attemptTelemetry(payment, attempt);
        }
        events.compensatingRefundCompleted(payment, attempt, refundReference, ticket.reason());
        String reason = ticket.reason();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter(REFUNDS_COUNTER, "reason", reason).increment();
            }
        });
        return true;
    }

    /** TX-2 (failure): FAILED with exponential backoff; the sweeper retries with the same Idempotency-Key. */
    @Transactional
    public void fail(RefundTicket ticket) {
        jdbc.sql("""
                        UPDATE compensating_refunds
                           SET status = 'FAILED',
                               retry_count = retry_count + 1,
                               next_retry_at = now() + make_interval(secs => :delay),
                               updated_at = now()
                         WHERE id = :id AND status IN ('REQUESTED', 'FAILED')""")
                .param("delay", seconds(backoffFor(currentRetries(ticket.refundId()))))
                .param("id", ticket.refundId())
                .update();
        meters.counter("paymesh_split_brain_refund_failures").increment();
    }

    /**
     * Sweeper claim (lease pattern, same as the reconciler): lock due REQUESTED/FAILED rows with
     * {@code SKIP LOCKED}, push {@code next_retry_at} out by the lease and commit immediately.
     */
    @Transactional
    public List<RefundTicket> claimDue(int limit) {
        return jdbc.sql("""
                        WITH due AS (
                            SELECT id FROM compensating_refunds
                             WHERE status IN ('REQUESTED', 'FAILED') AND next_retry_at <= now()
                             ORDER BY next_retry_at
                             LIMIT :limit
                             FOR UPDATE SKIP LOCKED)
                        UPDATE compensating_refunds r
                           SET next_retry_at = now() + make_interval(secs => :lease), updated_at = now()
                          FROM due, payment_attempts a
                         WHERE r.id = due.id AND a.id = r.duplicate_attempt_id
                        RETURNING r.id, r.payment_id, r.duplicate_attempt_id, r.psp_id, a.psp_attempt_key,
                                  r.amount_minor, r.reason""")
                .param("limit", limit)
                .param("lease", seconds(lease))
                .query((rs, n) -> new RefundTicket(rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class), rs.getObject("duplicate_attempt_id", UUID.class),
                        PspId.valueOf(rs.getString("psp_id")), rs.getString("psp_attempt_key"),
                        rs.getLong("amount_minor"), rs.getString("reason")))
                .list();
    }

    private int currentRetries(UUID refundId) {
        return jdbc.sql("SELECT retry_count FROM compensating_refunds WHERE id = :id").param("id", refundId)
                .query(Integer.class).optional().orElse(0);
    }

    private Duration backoffFor(int retries) {
        return backoff.get(Math.min(retries, backoff.size() - 1));
    }

    static double seconds(Duration d) {
        return d.toMillis() / 1000.0;
    }
}
