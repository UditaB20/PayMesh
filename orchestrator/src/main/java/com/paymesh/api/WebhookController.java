package com.paymesh.api;

import java.util.Map;
import java.util.Optional;

import com.paymesh.core.webhook.WebhookEvent;
import com.paymesh.core.webhook.WebhookTxHelper;
import com.paymesh.psp.PspId;
import com.paymesh.reconciliation.CompensatingRefundService;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /v1/webhooks/{pspId}}: HMAC-verified, deduplicated, monotonic PSP status callbacks.
 * Answers 401 for a missing/invalid signature (before any parsing or DB access), 400 for a malformed
 * body, and 200 for everything else, including duplicates and ignored regressions, so the PSP stops
 * retrying.
 */
@RestController
@RequestMapping("/v1/webhooks")
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final WebhookSignatureVerifier verifier;
    private final WebhookTxHelper tx;
    private final CompensatingRefundService refunds;
    private final JsonMapper json;
    private final MeterRegistry meters;

    public WebhookController(WebhookSignatureVerifier verifier, WebhookTxHelper tx, CompensatingRefundService refunds,
                             JsonMapper json, MeterRegistry meters) {
        this.verifier = verifier;
        this.tx = tx;
        this.refunds = refunds;
        this.json = json;
        this.meters = meters;
    }

    @PostMapping("/{pspId}")
    public ResponseEntity<Map<String, String>> receive(@PathVariable String pspId,
                                                       @RequestHeader(value = "X-Signature", required = false)
                                                       String signature,
                                                       @RequestBody(required = false) byte[] rawBody) {
        Optional<PspId> psp = parsePsp(pspId);
        if (psp.isEmpty() || !verifier.verify(pspId, rawBody, signature)) {
            meters.counter("paymesh_webhooks_rejected", "reason", "signature").increment();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "INVALID_SIGNATURE"));
        }
        WebhookEvent event;
        try {
            event = json.readValue(rawBody, WebhookEvent.class);
        } catch (JacksonException e) {
            event = null;
        }
        if (event == null || !event.isValid()) {
            meters.counter("paymesh_webhooks_rejected", "reason", "malformed").increment();
            return ResponseEntity.badRequest().body(Map.of("error", "MALFORMED_WEBHOOK"));
        }

        WebhookTxHelper.Result result = tx.process(psp.get(), event);
        // After commit: the refund's PSP call never runs inside the webhook transaction.
        result.refund().ifPresent(refunds::executeAsync);

        meters.counter("paymesh_webhooks_processed", "psp", pspId, "type", event.eventType(),
                "disposition", result.disposition().name()).increment();
        log.debug("webhook psp={} event={} type={} key={} -> {}", pspId, event.providerEventId(), event.eventType(),
                event.pspAttemptKey(), result.disposition());
        return ResponseEntity.ok(Map.of("disposition", result.disposition().name()));
    }

    private static Optional<PspId> parsePsp(String pspId) {
        try {
            return Optional.of(PspId.valueOf(pspId));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
