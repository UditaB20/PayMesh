package com.paymesh.simulator;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import com.paymesh.simulator.SimulatedPsp.Charge;
import com.paymesh.simulator.SimulatedPsp.ChargeStatus;
import com.paymesh.simulator.SimulatedPsp.DeclineType;
import com.paymesh.simulator.SimulatedPsp.Refund;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Card-network-facing endpoints of the simulated PSPs. Every authorization honours the
 * {@code Idempotency-Key} header: a replay returns the stored outcome and never charges twice,
 * and status inquiries tell the truth even when the authorize response was dropped.
 */
@RestController
@RequestMapping("/psp/{pspId}")
public class PspController {

    private final PspRegistry registry;

    public PspController(PspRegistry registry) {
        this.registry = registry;
    }

    public record AuthorizeRequest(long amountMinor, String currency, String cardBin, String cardToken) {
    }

    public record AuthorizeResponse(String pspId, String pspAttemptKey, String pspTransactionId, String status,
                                    String declineType, String declineCode) {
    }

    public record RefundRequest(String pspAttemptKey, long amountMinor) {
    }

    @PostMapping("/authorize")
    public ResponseEntity<?> authorize(@PathVariable String pspId,
                                       @RequestHeader("Idempotency-Key") String idempotencyKey,
                                       @RequestBody AuthorizeRequest request) throws InterruptedException {
        SimulatedPsp psp = registry.find(pspId).orElse(null);
        if (psp == null) {
            return unknownPsp(pspId);
        }
        psp.authorizeRequests.incrementAndGet();
        ChaosProfile profile = psp.profile().forBin(request.cardBin());
        sleepLatency(profile);

        Charge existing = psp.charges.get(idempotencyKey);
        if (existing != null) {
            return toResponse(psp, existing);
        }

        double roll = ThreadLocalRandom.current().nextDouble();
        double threshold = profile.requestLossRate();
        if (roll < threshold) {
            // Lost before processing: nothing persisted, caller sees a read timeout.
            Thread.sleep(profile.dropDelayMs());
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of("error", "REQUEST_LOST"));
        }
        threshold += profile.timeoutDropRate();
        if (roll < threshold) {
            // Money moves, but the response never makes it back in time.
            Charge charge = persist(psp, idempotencyKey, request, ChargeStatus.CAPTURED, null, null);
            Thread.sleep(profile.dropDelayMs());
            return toResponse(psp, charge);
        }
        threshold += profile.unavailableRate();
        if (roll < threshold) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "PSP_UNAVAILABLE"));
        }
        threshold += profile.hardDeclineRate();
        if (roll < threshold) {
            return toResponse(psp, persist(psp, idempotencyKey, request, ChargeStatus.DECLINED,
                    DeclineType.HARD, "do_not_honor"));
        }
        threshold += profile.softDeclineRate();
        if (roll < threshold) {
            return toResponse(psp, persist(psp, idempotencyKey, request, ChargeStatus.DECLINED,
                    DeclineType.SOFT, "issuer_unavailable"));
        }
        return toResponse(psp, persist(psp, idempotencyKey, request, ChargeStatus.CAPTURED, null, null));
    }

    @GetMapping("/payments/{pspAttemptKey}")
    public ResponseEntity<?> status(@PathVariable String pspId, @PathVariable String pspAttemptKey)
            throws InterruptedException {
        SimulatedPsp psp = registry.find(pspId).orElse(null);
        if (psp == null) {
            return unknownPsp(pspId);
        }
        psp.statusInquiries.incrementAndGet();
        ChaosProfile profile = psp.profile();
        if (ThreadLocalRandom.current().nextDouble() < profile.statusInquiryFailureRate()) {
            Thread.sleep(profile.inquiryStallMs());
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of("error", "INQUIRY_TIMEOUT"));
        }
        if (profile.statusInquiryHttpStatus() != null) {
            return ResponseEntity.status(profile.statusInquiryHttpStatus()).body(Map.of("error", "INQUIRY_ERROR"));
        }
        Charge charge = psp.charges.get(pspAttemptKey);
        if (profile.statusInquiryStatusOverride() != null) {
            return ResponseEntity.ok(new AuthorizeResponse(pspId, pspAttemptKey,
                    charge == null ? null : charge.pspTransactionId(), profile.statusInquiryStatusOverride(), null,
                    null));
        }
        if (charge == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new AuthorizeResponse(pspId, pspAttemptKey, null, "NOT_FOUND", null, null));
        }
        return ResponseEntity.ok(body(psp, charge));
    }

    @PostMapping("/refunds")
    public ResponseEntity<?> refund(@PathVariable String pspId,
                                    @RequestHeader("Idempotency-Key") String idempotencyKey,
                                    @RequestBody RefundRequest request) {
        SimulatedPsp psp = registry.find(pspId).orElse(null);
        if (psp == null) {
            return unknownPsp(pspId);
        }
        Refund prior = psp.refunds.get(idempotencyKey);
        if (prior != null) {
            return ResponseEntity.ok(Map.of("refundId", prior.refundId(), "status", "COMPLETED", "replayed", true));
        }
        Charge charge = psp.charges.get(request.pspAttemptKey());
        if (charge == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "CHARGE_NOT_FOUND"));
        }
        if (charge.status() != ChargeStatus.CAPTURED) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "CHARGE_NOT_REFUNDABLE", "status", charge.status().name()));
        }
        Refund refund = psp.refunds.computeIfAbsent(idempotencyKey, k -> {
            psp.charges.computeIfPresent(request.pspAttemptKey(), (key, c) -> c.refunded());
            return new Refund("re_" + UUID.randomUUID(), k, request.pspAttemptKey(), request.amountMinor(),
                    Instant.now());
        });
        return ResponseEntity.ok(Map.of("refundId", refund.refundId(), "status", "COMPLETED", "replayed", false));
    }

    private static Charge persist(SimulatedPsp psp, String key, AuthorizeRequest request, ChargeStatus status,
                                  DeclineType declineType, String declineCode) {
        // computeIfAbsent makes concurrent duplicates with the same key converge on one charge.
        return psp.charges.computeIfAbsent(key, k -> {
            if (status == ChargeStatus.CAPTURED) {
                psp.captures.incrementAndGet();
            }
            return new Charge(k, psp.pspId().toLowerCase() + "_tx_" + UUID.randomUUID(), status, declineType,
                    declineCode, request.amountMinor(), request.currency(), request.cardBin(), Instant.now());
        });
    }

    private static ResponseEntity<AuthorizeResponse> toResponse(SimulatedPsp psp, Charge charge) {
        HttpStatus status = charge.status() == ChargeStatus.DECLINED ? HttpStatus.PAYMENT_REQUIRED : HttpStatus.OK;
        return ResponseEntity.status(status).body(body(psp, charge));
    }

    private static AuthorizeResponse body(SimulatedPsp psp, Charge charge) {
        return new AuthorizeResponse(psp.pspId(), charge.pspAttemptKey(), charge.pspTransactionId(),
                charge.status().name(), charge.declineType() == null ? null : charge.declineType().name(),
                charge.declineCode());
    }

    private static void sleepLatency(ChaosProfile profile) throws InterruptedException {
        long latency = ThreadLocalRandom.current().nextDouble() < 0.01 ? profile.p99LatencyMs() : profile.baseLatencyMs();
        if (latency > 0) {
            Thread.sleep(latency);
        }
    }

    private static ResponseEntity<Map<String, String>> unknownPsp(String pspId) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "UNKNOWN_PSP", "pspId", pspId));
    }
}
