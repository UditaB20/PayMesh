package com.paymesh.simulator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import com.paymesh.simulator.SimulatedPsp.Charge;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Delivers signed PSP webhooks with programmable chaos: delay, duplicates (same {@code providerEventId}
 * delivered twice) and out-of-order delivery (a charge's events sent newest first, e.g. CAPTURED before
 * AUTHORIZED). Event timestamps always tell the truth; only delivery order lies.
 */
@Component
public class WebhookEmitter {

    private static final Logger log = LoggerFactory.getLogger(WebhookEmitter.class);

    /** Result of one delivered copy. */
    public record Delivery(String providerEventId, String eventType, int copy, int httpStatus, String responseBody) {
    }

    private final WebhookSettings settings;
    private final JsonMapper json;
    private final ExecutorService async = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    public WebhookEmitter(WebhookSettings settings, JsonMapper json) {
        this.settings = settings;
        this.json = json;
    }

    /** Webhook target for {@code psp}, or null if it sends none. */
    public String urlFor(SimulatedPsp psp, ChaosProfile profile) {
        if (profile.webhookUrl() != null) {
            return profile.webhookUrl();
        }
        String base = settings.baseUrl();
        return base == null || base.isBlank() ? null : base.replaceAll("/+$", "") + "/" + psp.pspId();
    }

    /** The events a charge in its current state produces, oldest first. */
    public static List<WebhookEvent> eventsFor(SimulatedPsp psp, Charge charge) {
        List<WebhookEvent> events = new ArrayList<>();
        switch (charge.status()) {
            case CAPTURED -> {
                events.add(event(psp, charge, "AUTHORIZED", charge.createdAt()));
                events.add(event(psp, charge, "CAPTURED", charge.createdAt().plusMillis(1)));
            }
            case DECLINED -> events.add(event(psp, charge, "FAILED", charge.createdAt()));
            case REFUNDED -> events.add(event(psp, charge, "REFUNDED", Instant.now()));
        }
        return events;
    }

    static WebhookEvent event(SimulatedPsp psp, Charge charge, String type, Instant at) {
        return new WebhookEvent("evt_" + psp.pspId().toLowerCase() + "_" + UUID.randomUUID(), psp.pspId(),
                charge.pspAttemptKey(), charge.pspTransactionId(), type, at, charge.amountMinor(),
                charge.declineType() == null ? null : charge.declineType().name(), charge.declineCode());
    }

    /** Asynchronously deliver the webhooks for a newly settled charge (or refund), applying the chaos profile. */
    public void onChargeChanged(SimulatedPsp psp, Charge charge, ChaosProfile profile) {
        String url = urlFor(psp, profile);
        if (url == null) {
            return;
        }
        List<WebhookEvent> events = eventsFor(psp, charge);
        if (events.size() > 1 && ThreadLocalRandom.current().nextDouble() < profile.outOfOrderWebhookRate()) {
            Collections.reverse(events);
            psp.webhooksReordered.incrementAndGet();
        }
        double duplicateRate = profile.duplicateWebhookRate();
        long delay = profile.webhookDelayMs();
        async.execute(() -> {
            sleep(delay);
            for (WebhookEvent e : events) {
                deliver(psp, url, e, 1);
                if (ThreadLocalRandom.current().nextDouble() < duplicateRate) {
                    psp.webhooksDuplicated.incrementAndGet();
                    deliver(psp, url, e, 2);
                }
            }
        });
    }

    /** Synchronous, deterministic emission for tests: {@code copies} deliveries of each event, optionally racing. */
    public List<Delivery> emitNow(SimulatedPsp psp, String url, List<WebhookEvent> events, int copies,
                                  boolean concurrent) throws Exception {
        List<Delivery> out = new ArrayList<>();
        for (WebhookEvent e : events) {
            if (concurrent && copies > 1) {
                List<Future<Delivery>> futures = new ArrayList<>();
                for (int c = 1; c <= copies; c++) {
                    int copy = c;
                    futures.add(async.submit(() -> deliver(psp, url, e, copy)));
                }
                for (Future<Delivery> f : futures) {
                    out.add(f.get());
                }
            } else {
                for (int c = 1; c <= copies; c++) {
                    out.add(deliver(psp, url, e, c));
                }
            }
        }
        return out;
    }

    private Delivery deliver(SimulatedPsp psp, String url, WebhookEvent event, int copy) {
        byte[] body = json.writeValueAsBytes(event);
        String secret = settings.secrets().getOrDefault(psp.pspId(), "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .header("X-Signature", WebhookSigner.sign(secret, body))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        int status = -1;
        String responseBody = null;
        for (int attempt = 1; attempt <= Math.max(1, settings.maxDeliveryAttempts()); attempt++) {
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                status = response.statusCode();
                responseBody = response.body();
                if (status < 500) {
                    break; // 2xx delivered; 4xx is permanent (bad signature / malformed)
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.debug("webhook delivery {} to {} failed: {}", event.providerEventId(), url, e.toString());
            }
            sleep(100L * attempt);
        }
        if (status >= 200 && status < 300) {
            psp.webhooksDelivered.incrementAndGet();
        } else {
            psp.webhooksFailed.incrementAndGet();
        }
        return new Delivery(event.providerEventId(), event.eventType(), copy, status, responseBody);
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @PreDestroy
    void shutdown() {
        async.shutdownNow();
        http.close();
    }
}
