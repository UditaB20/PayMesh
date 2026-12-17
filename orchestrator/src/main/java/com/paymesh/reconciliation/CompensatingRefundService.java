package com.paymesh.reconciliation;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.paymesh.core.RefundTicket;
import com.paymesh.psp.PspClient;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Split-brain auto-refund. TX-1 (the {@code compensating_refunds} INSERT that produced the
 * {@link RefundTicket}) has already committed; this class performs the non-transactional PSP call and
 * then TX-2. Deliberately NOT {@code @Transactional}: no connection is held during the HTTP call.
 */
@Service
public class CompensatingRefundService {

    private static final Logger log = LoggerFactory.getLogger(CompensatingRefundService.class);

    private final PspClient psp;
    private final RefundTxHelper tx;
    // Virtual threads; the current trace context travels with each task so TX-2's outbox event
    // continues the trace of whatever detected the split brain.
    private final ExecutorService executor = ContextExecutorService.wrap(Executors.newVirtualThreadPerTaskExecutor(),
            () -> ContextSnapshotFactory.builder().build().captureAll());

    public CompensatingRefundService(PspClient psp, RefundTxHelper tx) {
        this.psp = psp;
        this.tx = tx;
    }

    /** Fire-and-forget execution after the detecting transaction committed. Failures are retried by the sweeper. */
    public void executeAsync(RefundTicket ticket) {
        executor.execute(() -> execute(ticket));
    }

    /** Non-TX IO, then TX-2. Returns true if the refund is now COMPLETED. */
    public boolean execute(RefundTicket ticket) {
        try {
            PspClient.RefundResult result = psp.refund(ticket.psp(), ticket.idempotencyKey(), ticket.pspAttemptKey(),
                    ticket.amountMinor());
            if (result.completed()) {
                tx.complete(ticket, result.refundId());
                log.info("Compensating refund completed: payment={} attempt={} psp={} reason={} ref={}",
                        ticket.paymentId(), ticket.duplicateAttemptId(), ticket.psp(), ticket.reason(),
                        result.refundId());
                return true;
            }
            log.warn("Compensating refund failed: payment={} attempt={} psp={} http={} error={}", ticket.paymentId(),
                    ticket.duplicateAttemptId(), ticket.psp(), result.httpStatus(), result.error());
            tx.fail(ticket);
            return false;
        } catch (RuntimeException e) {
            log.error("Compensating refund crashed for attempt={}; the sweeper will retry", ticket.duplicateAttemptId(), e);
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }
}
