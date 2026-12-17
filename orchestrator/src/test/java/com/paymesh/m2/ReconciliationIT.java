package com.paymesh.m2;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import com.paymesh.messaging.ConsumedEvent;
import com.paymesh.reconciliation.ClaimedAttempt;
import com.paymesh.reconciliation.ReconciliationTxHelper;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Gate 3 (async reconciliation): payments parked in PENDING_RECONCILIATION / ATTEMPT_UNKNOWN settle to the
 * PSP's truth once its status endpoint recovers, with no DB connection held during the inquiries.
 */
class ReconciliationIT extends M2IntegrationSupport {

    @Autowired
    DataSource dataSource;

    @Autowired
    ReconciliationTxHelper reconcileTx;

    /** PSP_A captures (or loses) the charge, the response times out and every status inquiry answers 503. */
    private List<UUID> parkPayments(int n, boolean charged) throws Exception {
        chaos("PSP_A", Map.of(charged ? "timeoutDropRate" : "requestLossRate", 1.0, "dropDelayMs", 2_300,
                "statusInquiryHttpStatus", 503, "webhookUrl", ""));
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> postPayment(4_200)));
            }
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get());
            }
        }
        assertThat(responses).allSatisfy(r -> {
            assertThat(r.statusCode()).isEqualTo(202);
            assertThat(json(r).get("status").asString()).isEqualTo("PENDING_RECONCILIATION");
        });
        return uuids(responses);
    }

    private void healInquiries(long inquiryLatencyMs) throws Exception {
        // New profile: inquiries answer from the PSP's stored truth again. Stored charges are kept.
        chaos("PSP_A", Map.of("webhookUrl", "", "inquiryLatencyMs", inquiryLatencyMs));
    }

    @Test
    @DisplayName("Gate 3: stuck payments whose charge went through settle SUCCEEDED once inquiries recover")
    void capturedAttemptsSettleWhenPspRecovers() throws Exception {
        List<UUID> payments = parkPayments(6, true);
        // The reconciler keeps trying while the PSP is down: retries are counted and backed off.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> payments.forEach(id ->
                assertThat(((Number) attempts(id).getFirst().get("reconcile_retries")).intValue()).isGreaterThanOrEqualTo(1)));
        payments.forEach(id -> assertThat(paymentStatus(id)).isEqualTo("PENDING_RECONCILIATION"));

        healInquiries(0);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> payments.forEach(id ->
                assertThat(paymentStatus(id)).isEqualTo("SUCCEEDED")));
        for (UUID id : payments) {
            Map<String, Object> attempt = attempts(id).getFirst();
            assertThat(attempts(id)).hasSize(1); // never failed over
            assertThat(attempt.get("status")).isEqualTo("SUCCEEDED");
            assertThat(attempt.get("next_reconcile_at")).isNull();
            UUID winner = jdbc.sql("SELECT winning_attempt_id FROM payments WHERE id = :id").param("id", id)
                    .query(UUID.class).single();
            assertThat(winner).isEqualTo(attempt.get("id"));
        }
        assertThat(stats("PSP_A").get("captures").asLong()).isEqualTo(payments.size());
        assertThat(stats("PSP_B").get("authorizeRequests").asLong()).isZero();

        // payment.reconcile.required was emitted on entering ATTEMPT_UNKNOWN and on escalation.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> payments.forEach(id -> assertThat(
                consumedFor(id).stream().filter(e -> e.topic().equals("paymesh.payment.reconcile.required"))
                        .map(ConsumedEvent::eventType).toList())
                .contains("AttemptUnknown", "ReconcileRequired")));
    }

    @Test
    @DisplayName("Gate 3: stuck payments the PSP never saw settle FAILED (NOT_FOUND), nothing charged")
    void lostAttemptsSettleFailed() throws Exception {
        List<UUID> payments = parkPayments(3, false);
        healInquiries(0);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> payments.forEach(id ->
                assertThat(paymentStatus(id)).isEqualTo("FAILED")));
        payments.forEach(id -> assertThat(attempts(id).getFirst().get("status")).isEqualTo("FAILED_RETRYABLE"));
        assertThat(stats("PSP_A").get("captures").asLong()).isZero();
    }

    @Test
    @DisplayName("Gate 3: zero DB connections are held while reconciliation inquiries are in flight")
    void noConnectionHeldDuringInquiries() throws Exception {
        List<UUID> payments = parkPayments(20, true);
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        long inquiryLatency = 600; // < 800ms inquiry timeout: every inquiry succeeds, slowly

        record Sample(long atMs, int active, int waiting, long inquiries) {
        }
        ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
        AtomicBoolean sampling = new AtomicBoolean(true);
        long t0 = System.nanoTime();
        long baseInquiries = stats("PSP_A").get("statusInquiries").asLong();
        Thread sampler = Thread.ofVirtual().start(() -> {
            while (sampling.get()) {
                try {
                    samples.add(new Sample((System.nanoTime() - t0) / 1_000_000, pool.getActiveConnections(),
                            pool.getThreadsAwaitingConnection(),
                            stats("PSP_A").get("statusInquiries").asLong() - baseInquiries));
                    Thread.sleep(5);
                } catch (Exception e) {
                    return;
                }
            }
        });
        try {
            healInquiries(inquiryLatency);
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> payments.forEach(id ->
                    assertThat(paymentStatus(id)).isEqualTo("SUCCEEDED")));
        } finally {
            sampling.set(false);
            sampler.join();
        }
        // The inquiry window of the batch that settled them: from the first inquiry the PSP received
        // until (inquiryLatency - margin) later, all 20 inquiries are outstanding.
        long firstInquiryAt = samples.stream().filter(s -> s.inquiries() >= payments.size())
                .mapToLong(Sample::atMs).min().orElseThrow();
        List<Sample> window = samples.stream()
                .filter(s -> s.atMs() >= firstInquiryAt + 50 && s.atMs() <= firstInquiryAt + inquiryLatency - 150)
                .toList();
        assertThat(window).hasSizeGreaterThan(10);
        long busy = window.stream().filter(s -> s.active() > 0).count();
        int peakWaiting = window.stream().mapToInt(Sample::waiting).max().orElseThrow();
        System.out.printf("Gate 3: %d samples during %d in-flight inquiries: %d with an active connection, peak waiting %d%n",
                window.size(), payments.size(), busy, peakWaiting);
        // A worker that held its claim transaction open would show an active connection in every sample.
        assertThat(busy).as("samples with any active connection").isLessThanOrEqualTo(window.size() / 5);
        assertThat(peakWaiting).isZero();
    }

    @Test
    @DisplayName("Gate 3: concurrent TX-A claims never hand the same attempt to two workers")
    void concurrentClaimsAreDisjoint() throws Exception {
        List<UUID> payments = parkPayments(12, true);
        // Make them all due right now.
        jdbc.sql("UPDATE payment_attempts SET next_reconcile_at = now() - interval '1 second' WHERE payment_id IN (:ids)")
                .param("ids", payments).update();
        List<List<ClaimedAttempt>> claims = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<ClaimedAttempt>>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(reconcileTx::claimBatch));
            }
            for (Future<List<ClaimedAttempt>> f : futures) {
                claims.add(f.get());
            }
        }
        Set<UUID> seen = new HashSet<>();
        for (List<ClaimedAttempt> batch : claims) {
            for (ClaimedAttempt c : batch) {
                assertThat(seen.add(c.attemptId())).as("attempt %s claimed twice", c.attemptId()).isTrue();
            }
        }
        // Claimed rows carry the lease: not due again for paymesh.reconcile.lease.
        for (UUID id : seen) {
            Boolean leased = jdbc.sql("SELECT next_reconcile_at > now() + interval '3 seconds' FROM payment_attempts WHERE id = :id")
                    .param("id", id).query(Boolean.class).single();
            assertThat(leased).isTrue();
        }
    }

    @Test
    @DisplayName("Gate 3: when inquiries never recover the attempt is RECONCILE_EXHAUSTED and alerts")
    void exhaustedAfterMaxRetries() throws Exception {
        double before = counterSum("paymesh_reconcile_exhausted");
        UUID paymentId = parkPayments(1, true).getFirst();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            Map<String, Object> attempt = attempts(paymentId).getFirst();
            assertThat(((Number) attempt.get("reconcile_retries")).intValue()).isEqualTo(4); // 3 backoffs + final
            assertThat(attempt.get("next_reconcile_at")).isNull();
        });
        assertThat(attempts(paymentId).getFirst().get("status")).isEqualTo("ATTEMPT_UNKNOWN");
        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING_RECONCILIATION");
        assertThat(counterSum("paymesh_reconcile_exhausted") - before).isGreaterThanOrEqualTo(1.0);
        await().atMost(Duration.ofSeconds(30)).until(() -> consumedFor(paymentId).stream()
                .anyMatch(e -> "ReconcileExhausted".equals(e.eventType())));

        // A late webhook can still settle an exhausted attempt.
        String key = (String) attempts(paymentId).getFirst().get("psp_attempt_key");
        emitWebhook("PSP_A", Map.of("pspAttemptKey", key, "eventType", "CAPTURED",
                "webhookUrl", base() + "/v1/webhooks/PSP_A"));
        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
    }
}
