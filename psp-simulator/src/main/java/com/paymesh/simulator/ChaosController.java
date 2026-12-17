package com.paymesh.simulator;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.paymesh.simulator.SimulatedPsp.Charge;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Live fault injection, without restarting the simulator. */
@RestController
@RequestMapping("/chaos")
public class ChaosController {

    private final PspRegistry registry;
    private final WebhookEmitter webhooks;

    public ChaosController(PspRegistry registry, WebhookEmitter webhooks) {
        this.registry = registry;
        this.webhooks = webhooks;
    }

    /**
     * Deterministic webhook trigger for integration tests.
     *
     * @param pspAttemptKey     the attempt key the webhook refers to
     * @param eventType         AUTHORIZED, CAPTURED, FAILED or REFUNDED
     * @param providerEventId   optional; reuse one to simulate a redelivery
     * @param copies            how many times to deliver it (default 1); duplicates share the providerEventId
     * @param concurrent        deliver the copies in parallel (races the orchestrator's dedup)
     * @param materializeCharge for CAPTURED: create the captured charge first, so a later refund is real
     * @param amountMinor       amount of a materialized charge
     * @param eventTimestamp    optional; defaults to now
     * @param declineType       for FAILED: HARD or SOFT
     * @param webhookUrl        optional override of the PSP's webhook URL
     */
    public record EmitWebhookRequest(String pspAttemptKey, String eventType, String providerEventId, Integer copies,
                                     Boolean concurrent, Boolean materializeCharge, Long amountMinor,
                                     Instant eventTimestamp, String declineType, String webhookUrl) {
    }

    @PostMapping("/{pspId}/emit-webhook")
    public ResponseEntity<?> emitWebhook(@PathVariable String pspId, @RequestBody EmitWebhookRequest req)
            throws Exception {
        SimulatedPsp psp = registry.find(pspId).orElse(null);
        if (psp == null) {
            return ResponseEntity.notFound().build();
        }
        String url = req.webhookUrl() != null ? req.webhookUrl() : webhooks.urlFor(psp, psp.profile());
        if (url == null || req.pspAttemptKey() == null || req.eventType() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "pspAttemptKey, eventType and a webhook URL are required"));
        }
        Charge charge = psp.charges.get(req.pspAttemptKey());
        if (Boolean.TRUE.equals(req.materializeCharge()) && "CAPTURED".equals(req.eventType())) {
            charge = PspController.materializeCapture(psp, req.pspAttemptKey(),
                    req.amountMinor() == null ? 0 : req.amountMinor());
        }
        WebhookEvent event = new WebhookEvent(
                req.providerEventId() != null ? req.providerEventId() : "evt_" + pspId.toLowerCase() + "_" + UUID.randomUUID(),
                pspId, req.pspAttemptKey(), charge == null ? null : charge.pspTransactionId(), req.eventType(),
                req.eventTimestamp() != null ? req.eventTimestamp() : Instant.now(),
                charge == null ? req.amountMinor() : Long.valueOf(charge.amountMinor()), req.declineType(), null);
        int copies = req.copies() == null || req.copies() < 1 ? 1 : req.copies();
        return ResponseEntity.ok(webhooks.emitNow(psp, url, List.of(event), copies,
                Boolean.TRUE.equals(req.concurrent())));
    }

    @PutMapping("/{pspId}")
    public ResponseEntity<ChaosProfile> put(@PathVariable String pspId, @RequestBody ChaosProfile profile) {
        return registry.find(pspId)
                .map(psp -> {
                    psp.profile(profile);
                    return ResponseEntity.ok(psp.profile());
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{pspId}")
    public ResponseEntity<ChaosProfile> get(@PathVariable String pspId) {
        return registry.find(pspId).map(psp -> ResponseEntity.ok(psp.profile()))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{pspId}/stats")
    public ResponseEntity<SimulatedPsp.Stats> stats(@PathVariable String pspId) {
        return registry.find(pspId).map(psp -> ResponseEntity.ok(psp.stats()))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/stats")
    public List<SimulatedPsp.Stats> allStats() {
        List<SimulatedPsp.Stats> out = new ArrayList<>();
        registry.all().forEach(psp -> out.add(psp.stats()));
        return out;
    }

    /** Restores every PSP to a healthy profile and forgets all charges (test isolation). */
    @DeleteMapping
    public ResponseEntity<Void> resetAll() {
        registry.resetAll();
        return ResponseEntity.noContent().build();
    }
}
