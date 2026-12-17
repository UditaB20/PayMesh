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
 * and status inquiries tell the truth even when the authorize response was dropped. Every new outcome
 * (and every refund) is also announced through signed webhooks, see {@link WebhookEmitter}.
 */
@RestController
@RequestMapping("/psp/{pspId}")
public class PspController {

    private final PspRegistry registry;
    private final WebhookEmitter webhooks;

    public PspController(PspRegistry registry, WebhookEmitter webhooks) {
        this.registry = registry;
        this.webhooks = webhooks;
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
        threshold += profile.ghostCaptureRate();
        if (roll < threshold) {
            // Looks lost (inquiry says NOT_FOUND), but the PSP captures it later and sends CAPTURED.
            ghostCapture(psp, idempotencyKey, request, profile);
            Thread.sleep(profile.dropDelayMs());
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of("error", "REQUEST_LOST"));
        }
        threshold += profile.timeoutDropRate();
        if (roll < threshold) {
            // Money moves, but the response never makes it back in time.
            Charge charge = settle(psp, profile, idempotencyKey, request, ChargeStatus.CAPTURED, null, null);
            Thread.sleep(profile.dropDelayMs());
            return toResponse(psp, charge);
        }
        threshold += profile.unavailableRate();
        if (roll < threshold) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "PSP_UNAVAILABLE"));
        }
        threshold += profile.hardDeclineRate();
        Charge charge;
        if (roll < threshold) {
            charge = settle(psp, profile, idempotencyKey, request, ChargeStatus.DECLINED, DeclineType.HARD,
                    "do_not_honor");
        } else if (roll < threshold + profile.softDeclineRate()) {
            charge = settle(psp, profile, idempotencyKey, request, ChargeStatus.DECLINED, DeclineType.SOFT,
                    "issuer_unavailable");
        } else {
            charge = settle(psp, profile, idempotencyKey, request, ChargeStatus.CAPTURED, null, null);
        }
        if (profile.postProcessingLatencyMs() > 0) {
            Thread.sleep(profile.postProcessingLatencyMs()); // lets webhooks overtake this response
        }
        return toResponse(psp, charge);
    }

    /** Persists the outcome and, if this call created it, queues its webhooks. */
    private Charge settle(SimulatedPsp psp, ChaosProfile profile, String key, AuthorizeRequest request,
                          ChargeStatus status, DeclineType declineType, String declineCode) {
        Persisted persisted = persist(psp, key, request, status, declineType, declineCode);
        if (persisted.created()) {
            webhooks.onChargeChanged(psp, persisted.charge(), profile);
        }
        return persisted.charge();
    }

    private void ghostCapture(SimulatedPsp psp, String key, AuthorizeRequest request, ChaosProfile profile) {
        Thread.ofVirtual().start(() -> {
            try {
                // Materializes after the caller's read timeout AND its status inquiry have both passed.
                Thread.sleep(profile.dropDelayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            settle(psp, profile, key, request, ChargeStatus.CAPTURED, null, null);
        });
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
        if (profile.inquiryLatencyMs() > 0) {
            Thread.sleep(profile.inquiryLatencyMs());
        }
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
        boolean[] created = {false};
        Refund refund = psp.refunds.computeIfAbsent(idempotencyKey, k -> {
            created[0] = true;
            psp.charges.computeIfPresent(request.pspAttemptKey(), (key, c) -> c.refunded());
            return new Refund("re_" + UUID.randomUUID(), k, request.pspAttemptKey(), request.amountMinor(),
                    Instant.now());
        });
        if (created[0]) {
            Charge refunded = psp.charges.get(request.pspAttemptKey());
            if (refunded != null) {
                webhooks.onChargeChanged(psp, refunded, psp.profile());
            }
        }
        return ResponseEntity.ok(Map.of("refundId", refund.refundId(), "status", "COMPLETED",
                "replayed", !created[0]));
    }

    private record Persisted(Charge charge, boolean created) {
    }

    private static Persisted persist(SimulatedPsp psp, String key, AuthorizeRequest request, ChargeStatus status,
                                     DeclineType declineType, String declineCode) {
        // computeIfAbsent makes concurrent duplicates with the same key converge on one charge.
        boolean[] created = {false};
        Charge charge = psp.charges.computeIfAbsent(key, k -> {
            created[0] = true;
            if (status == ChargeStatus.CAPTURED) {
                psp.captures.incrementAndGet();
            }
            return new Charge(k, psp.pspId().toLowerCase() + "_tx_" + UUID.randomUUID(), status, declineType,
                    declineCode, request.amountMinor(), request.currency(), request.cardBin(), Instant.now());
        });
        return new Persisted(charge, created[0]);
    }

    /** Creates a captured charge out of band (used by {@code POST /chaos/{pspId}/emit-webhook}). */
    static Charge materializeCapture(SimulatedPsp psp, String key, long amountMinor) {
        return persist(psp, key, new AuthorizeRequest(amountMinor, "INR", "000000", "tok_materialized"),
                ChargeStatus.CAPTURED, null, null).charge();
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
