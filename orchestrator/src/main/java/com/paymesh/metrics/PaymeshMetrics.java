package com.paymesh.metrics;

import com.paymesh.core.OutcomeCategory;
import com.paymesh.psp.PspId;
import com.paymesh.routing.RoutingMode;
import com.paymesh.routing.Selection;
import com.paymesh.routing.bandit.BanditProperties;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

/**
 * Milestone 3 business metrics. Label values are bounded: {@code card_bin} is one of
 * {@code paymesh.bandit.metric-card-bins} or {@code other}, the rest are enums.
 */
@Component
public class PaymeshMetrics {

    private final MeterRegistry meters;
    private final BanditProperties props;

    public PaymeshMetrics(MeterRegistry meters, BanditProperties props) {
        this.meters = meters;
        this.props = props;
    }

    /** {@code paymesh_payments_total{status, strategy}}: once per new payment, with its status when checkout returns. */
    public void payment(String status, RoutingMode mode) {
        meters.counter("paymesh_payments_total", "status", status, "strategy", mode.name()).increment();
    }

    /** {@code paymesh_attempt_outcomes_total{psp, outcome, card_bin}}: once per PSP call. */
    public void attemptOutcome(PspId psp, OutcomeCategory outcome, String cardBin) {
        meters.counter("paymesh_attempt_outcomes_total", "psp", psp.name(), "outcome", outcome.name(),
                "card_bin", props.binLabel(cardBin)).increment();
    }

    /** {@code paymesh_router_selections_total{psp, strategy, card_bin, reason}}: once per attempt started. */
    public void selection(Selection selection, String cardBin) {
        meters.counter("paymesh_router_selections_total", "psp", selection.psp().name(),
                "strategy", selection.mode().name(), "card_bin", props.binLabel(cardBin),
                "reason", selection.reason().label()).increment();
    }
}
