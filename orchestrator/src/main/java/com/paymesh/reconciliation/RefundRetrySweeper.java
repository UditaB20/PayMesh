package com.paymesh.reconciliation;

import java.util.List;

import com.paymesh.core.RefundTicket;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retries compensating refunds that are REQUESTED (the detecting node crashed before calling the PSP)
 * or FAILED (the PSP refused or timed out). The PSP call reuses {@code Idempotency-Key:
 * refund:<duplicate_attempt_id>}, so a retry can never refund twice.
 */
@Component
@ConditionalOnProperty(name = "paymesh.refunds.sweeper-enabled", havingValue = "true", matchIfMissing = true)
public class RefundRetrySweeper {

    private final RefundTxHelper tx;
    private final CompensatingRefundService refunds;
    private final int batchSize;

    public RefundRetrySweeper(RefundTxHelper tx, CompensatingRefundService refunds,
                              @Value("${paymesh.refunds.batch-size:20}") int batchSize) {
        this.tx = tx;
        this.refunds = refunds;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${paymesh.refunds.sweep-interval:5s}",
            initialDelayString = "${paymesh.refunds.sweep-interval:5s}")
    public void sweep() {
        List<RefundTicket> due = tx.claimDue(batchSize); // TX: claim + lease, committed before any IO
        due.forEach(refunds::execute);                    // IO + TX-2 per refund, no TX held here
    }
}
