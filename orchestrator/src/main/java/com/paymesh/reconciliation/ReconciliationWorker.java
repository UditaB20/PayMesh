package com.paymesh.reconciliation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.paymesh.psp.PspClient;
import com.paymesh.psp.StatusInquiryResult;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Lease-based async reconciliation of ATTEMPT_UNKNOWN attempts, in three phases per tick:
 * <ol>
 *   <li>TX-A {@link ReconciliationTxHelper#claimBatch()}: {@code FOR UPDATE SKIP LOCKED} + lease bump, commit;</li>
 *   <li>IO, no transaction: one status inquiry per claimed attempt, concurrently on virtual threads;</li>
 *   <li>TX-B {@link ReconciliationTxHelper#applyReconciliationResult} per attempt.</li>
 * </ol>
 * This class is deliberately NOT {@code @Transactional}: no row lock and no pooled connection is held
 * while a PSP is being asked.
 */
@Component
@ConditionalOnProperty(name = "paymesh.reconcile.enabled", havingValue = "true", matchIfMissing = true)
public class ReconciliationWorker {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationWorker.class);

    private final ReconciliationTxHelper tx;
    private final PspClient psp;
    private final CompensatingRefundService refunds;
    private final MeterRegistry meters;

    public ReconciliationWorker(ReconciliationTxHelper tx, PspClient psp, CompensatingRefundService refunds,
                                MeterRegistry meters) {
        this.tx = tx;
        this.psp = psp;
        this.refunds = refunds;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${paymesh.reconcile.poll-interval:2s}",
            initialDelayString = "${paymesh.reconcile.poll-interval:2s}")
    public void tick() {
        reconcileOnce();
    }

    /** One full claim / inquire / apply cycle. Returns the number of attempts claimed. */
    public int reconcileOnce() {
        List<ClaimedAttempt> claimed = tx.claimBatch();
        if (claimed.isEmpty()) {
            return 0;
        }
        List<StatusInquiryResult> results = inquireAll(claimed);
        for (int i = 0; i < claimed.size(); i++) {
            ClaimedAttempt claim = claimed.get(i);
            try {
                ReconciliationTxHelper.Applied applied = tx.applyReconciliationResult(claim, results.get(i));
                meters.counter("paymesh_reconcile_results", "result", applied.result().name()).increment();
                if (applied.result() == ReconciliationTxHelper.Result.EXHAUSTED) {
                    meters.counter("paymesh_reconcile_exhausted").increment();
                    log.error("RECONCILE_EXHAUSTED: attempt={} payment={} psp={} still unknown after {} inquiries",
                            claim.attemptId(), claim.paymentId(), claim.psp(), claim.reconcileRetries() + 1);
                }
                applied.refund().ifPresent(refunds::executeAsync);
            } catch (RuntimeException e) {
                // The lease expires and the attempt is claimed again later.
                log.warn("Reconciliation TX-B failed for attempt={}; will retry after the lease", claim.attemptId(), e);
            }
        }
        return claimed.size();
    }

    private List<StatusInquiryResult> inquireAll(List<ClaimedAttempt> claimed) {
        try (ExecutorService io = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<StatusInquiryResult>> futures = new ArrayList<>(claimed.size());
            for (ClaimedAttempt claim : claimed) {
                futures.add(io.submit(() -> psp.inquire(claim.psp(), claim.pspAttemptKey())));
            }
            List<StatusInquiryResult> out = new ArrayList<>(claimed.size());
            for (Future<StatusInquiryResult> f : futures) {
                out.add(join(f));
            }
            return out;
        }
    }

    private static StatusInquiryResult join(Future<StatusInquiryResult> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StatusInquiryResult.unknown();
        } catch (ExecutionException e) {
            return StatusInquiryResult.unknown();
        }
    }
}
