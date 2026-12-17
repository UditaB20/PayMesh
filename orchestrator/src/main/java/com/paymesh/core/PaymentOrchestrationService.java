package com.paymesh.core;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.paymesh.core.OutcomeClassifier.Classification;
import com.paymesh.psp.PspCallResult;
import com.paymesh.psp.PspClient;
import com.paymesh.psp.PspId;
import com.paymesh.psp.StatusInquiryResult;
import com.paymesh.reconciliation.CompensatingRefundService;
import com.paymesh.routing.RoutingContext;
import com.paymesh.routing.RoutingStrategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Drives one payment through TX-1 -> PSP IO -> TX-2, failing over when (and only when) the previous
 * PSP provably did not charge.
 *
 * <p>This class is deliberately NOT {@code @Transactional}: it holds no database connection while
 * talking to a PSP. All persistence goes through {@link PaymentTxHelper}, one short transaction per call.
 */
@Service
public class PaymentOrchestrationService {

    private static final Logger log = LoggerFactory.getLogger(PaymentOrchestrationService.class);

    private final PaymentTxHelper tx;
    private final PspClient psp;
    private final OutcomeClassifier classifier;
    private final RoutingStrategy router;
    private final CompensatingRefundService refunds;
    private final int maxFailovers;

    public PaymentOrchestrationService(PaymentTxHelper tx, PspClient psp, OutcomeClassifier classifier,
                                       RoutingStrategy router, CompensatingRefundService refunds,
                                       @Value("${paymesh.routing.max-failovers:2}") int maxFailovers) {
        this.tx = tx;
        this.refunds = refunds;
        this.psp = psp;
        this.classifier = classifier;
        this.router = router;
        this.maxFailovers = maxFailovers;
    }

    public PaymentView createPayment(PaymentCommand cmd) {
        RoutingContext ctx = new RoutingContext(cmd.cardBin(), cmd.currency(), cmd.amountMinor());
        PspId first = router.select(ctx, Set.of()).orElseThrow(NoEligiblePspException::new);

        PaymentTxHelper.Reservation reservation = tx.reservePayment(cmd, first, router.name());
        return switch (reservation) {
            case PaymentTxHelper.Existing existing -> {
                if (!existing.payment().samePayloadAs(cmd)) {
                    throw new IdempotencyConflictException(
                            "Idempotency-Key was already used with a different payment payload");
                }
                yield existing.payment();
            }
            case PaymentTxHelper.Created created -> {
                execute(created.attempt(), ctx, cmd);
                yield tx.load(created.attempt().paymentId());
            }
        };
    }

    public PaymentView getPayment(UUID id) {
        return tx.load(id);
    }

    private void execute(AttemptRef first, RoutingContext ctx, PaymentCommand cmd) {
        PspClient.AuthorizePayload payload = new PspClient.AuthorizePayload(cmd.amountMinor(), cmd.currency(),
                cmd.cardBin(), cmd.cardToken());
        Set<PspId> tried = EnumSet.noneOf(PspId.class);
        AttemptRef attempt = first;

        while (true) {
            tried.add(attempt.psp());

            // ---- IO phase: no transaction, no connection held.
            PspCallResult call = psp.authorize(attempt.psp(), attempt.pspAttemptKey(), payload);
            Classification outcome = classifier.classify(call);
            log.debug("payment={} attempt={} psp={} outcome={} latency={}ms", attempt.paymentId(),
                    attempt.attemptNumber(), attempt.psp(), outcome.category(), call.latencyMs());

            PaymentTxHelper.Settled settled = switch (outcome.category()) {
                case SUCCEEDED -> tx.finalizeSucceeded(attempt, outcome.category(), call.pspTransactionId(),
                        call.latencyMs());
                case HARD_DECLINE -> tx.finalizeHardDecline(attempt, outcome.category(), outcome.declineCode(),
                        call.pspTransactionId(), call.latencyMs());
                case RETRYABLE_FAILURE -> tx.markRetryable(attempt, outcome.category(), outcome.declineCode(),
                        call.latencyMs());
                case AMBIGUOUS_TIMEOUT -> resolveAmbiguous(attempt, outcome, call);
            };
            settled.refund().ifPresent(refunds::executeAsync);

            // Follow what the attempt actually ended up as: a webhook may have settled it first.
            switch (settled.attemptStatus()) {
                case FAILED_RETRYABLE -> {
                    // Failover (only reached when the last PSP provably did not charge).
                }
                case HARD_DECLINED -> {
                    tx.declinePaymentIfOpen(attempt.paymentId());
                    return; // never fail over a hard decline
                }
                default -> {
                    // SUCCEEDED / REFUNDED: settled. ATTEMPT_UNKNOWN: parked for the reconciler.
                    return;
                }
            }

            int failoversUsed = attempt.attemptNumber() - 1;
            Optional<PspId> next = failoversUsed < maxFailovers ? router.select(ctx, tried) : Optional.empty();
            if (next.isEmpty()) {
                tx.failPayment(attempt.paymentId());
                return;
            }
            Optional<AttemptRef> reserved = tx.reserveNextAttempt(attempt.paymentId(), attempt.attemptNumber() + 1,
                    next.get());
            if (reserved.isEmpty()) {
                return; // the payment was settled concurrently (e.g. a late webhook captured an earlier attempt)
            }
            attempt = reserved.get();
        }
    }

    /**
     * AMBIGUOUS_TIMEOUT: persist the uncertainty first (so a crash here still leaves a reconcilable row),
     * run the single bounded status inquiry, and either settle, fail over, or park for reconciliation.
     */
    private PaymentTxHelper.Settled resolveAmbiguous(AttemptRef attempt, Classification outcome, PspCallResult call) {
        PaymentTxHelper.Settled unknown = tx.markUnknown(attempt, outcome.declineCode(), call.latencyMs());
        if (unknown.attemptStatus() != AttemptStatus.ATTEMPT_UNKNOWN) {
            return unknown; // a webhook settled it while the authorize call was outstanding
        }
        StatusInquiryResult inquiry = psp.inquire(attempt.psp(), attempt.pspAttemptKey());
        log.debug("payment={} attempt={} status inquiry={}", attempt.paymentId(), attempt.attemptNumber(),
                inquiry.status());
        return switch (inquiry.status()) {
            case CAPTURED -> tx.finalizeSucceeded(attempt, OutcomeCategory.AMBIGUOUS_TIMEOUT,
                    inquiry.pspTransactionId(), call.latencyMs());
            case HARD_DECLINED -> tx.finalizeHardDecline(attempt, OutcomeCategory.AMBIGUOUS_TIMEOUT,
                    inquiry.declineCode(), inquiry.pspTransactionId(), call.latencyMs());
            case NOT_FOUND, FAILED -> tx.markRetryable(attempt, OutcomeCategory.AMBIGUOUS_TIMEOUT,
                    inquiry.status() == StatusInquiryResult.Status.NOT_FOUND
                            ? "status_inquiry_not_found" : inquiry.declineCode(),
                    null);
            // Money may have moved. Never fail over: hand off to reconciliation.
            case UNKNOWN -> tx.escalateToReconciliation(attempt);
        };
    }
}
