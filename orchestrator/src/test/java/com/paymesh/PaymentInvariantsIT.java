package com.paymesh;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import com.paymesh.simulator.PspSimulatorApplication;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Milestone 1 correctness gate. Runs the real orchestrator against PostgreSQL 18 (Testcontainers) and
 * the real PSP chaos simulator, booted in-process on a random port so that timeouts, dropped
 * responses and status inquiries all happen over real HTTP sockets.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentInvariantsIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine")
            .withCommand("postgres", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=2GB");

    private static ConfigurableApplicationContext simulator;
    private static String simulatorUrl;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    DataSource dataSource;

    @DynamicPropertySource
    static void wireSimulator(DynamicPropertyRegistry registry) {
        startSimulator();
        registry.add("paymesh.psp.base-url", () -> simulatorUrl);
    }

    private static synchronized void startSimulator() {
        if (simulator != null) {
            return;
        }
        simulator = PspSimulatorApplication.start(
                "--server.port=0",
                // The orchestrator's persistence stack is on this test classpath; the simulator needs none of it.
                "--spring.autoconfigure.exclude="
                        + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                        + "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
                "--spring.jmx.enabled=false");
        simulatorUrl = "http://localhost:" + simulator.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stopSimulator() {
        if (simulator != null) {
            simulator.close();
            simulator = null;
        }
    }

    @BeforeEach
    void resetChaos() throws Exception {
        send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos")).DELETE().build());
    }

    @AfterEach
    void outboxStaysEmpty() {
        // Every TX-2 inserted and deleted its outbox rows in the same transaction.
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single()).isZero();
    }

    // ---------------------------------------------------------------------------------------------
    // M1 gate (1): 50 concurrent identical requests -> exactly 1 payment and 1 charge
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("50 concurrent duplicate idempotency requests create exactly 1 payment and 1 charge")
    void concurrentDuplicatesCreateExactlyOnePaymentAndOneCharge() throws Exception {
        chaos("PSP_A", Map.of("baseLatencyMs", 300)); // keep the winner in flight while duplicates arrive
        String key = "idem-" + UUID.randomUUID();
        String body = paymentBody(49_900, "INR", "424242", "tok_concurrent");

        int n = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return postPayment("merchant-1", key, body);
                }));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get());
            }

            Set<Integer> codes = responses.stream().map(HttpResponse::statusCode).collect(Collectors.toSet());
            assertThat(codes).isSubsetOf(200, 202);
            assertThat(responses).anyMatch(r -> r.statusCode() == 200);
            Set<String> paymentIds = responses.stream().map(r -> json(r).get("paymentId").asString())
                    .collect(Collectors.toSet());
            assertThat(paymentIds).hasSize(1);

            UUID paymentId = UUID.fromString(paymentIds.iterator().next());
            assertThat(jdbc.sql("SELECT count(*) FROM payments WHERE merchant_id = 'merchant-1' "
                    + "AND merchant_idempotency_key = :k").param("k", key).query(Long.class).single()).isEqualTo(1);
            assertThat(attemptCount(paymentId)).isEqualTo(1);
            assertThat(statusOf(paymentId)).isEqualTo("SUCCEEDED");

            assertThat(stats("PSP_A").get("authorizeRequests").asLong()).isEqualTo(1);
            assertThat(stats("PSP_A").get("captures").asLong()).isEqualTo(1);
            assertThat(totalCaptures()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Replaying a completed request returns the cached result without calling the PSP again")
    void replayAfterCompletionReturnsCachedResponse() throws Exception {
        String key = "idem-" + UUID.randomUUID();
        String body = paymentBody(1_000, "USD", "424242", "tok_replay");

        HttpResponse<String> first = postPayment("merchant-1", key, body);
        HttpResponse<String> second = postPayment("merchant-1", key, body);

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(json(second).get("paymentId").asString()).isEqualTo(json(first).get("paymentId").asString());
        assertThat(stats("PSP_A").get("authorizeRequests").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("Reusing an Idempotency-Key with a different payload is rejected with 409")
    void idempotencyKeyWithDifferentPayloadIsRejected() throws Exception {
        String key = "idem-" + UUID.randomUUID();
        assertThat(postPayment("merchant-1", key, paymentBody(1_000, "USD", "424242", "tok_a")).statusCode())
                .isEqualTo(200);

        HttpResponse<String> conflict = postPayment("merchant-1", key, paymentBody(2_000, "USD", "424242", "tok_a"));

        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code").asString()).isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");
        assertThat(totalCaptures()).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------------------------
    // M1 gate (2): HARD_DECLINE triggers 0 failovers
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Hard decline is terminal: 402, 1 attempt, 0 failovers")
    void hardDeclineTriggersZeroFailovers() throws Exception {
        chaos("PSP_A", Map.of("hardDeclineRate", 1.0));

        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(5_000, "INR", "424242", "tok_hard"));

        assertThat(response.statusCode()).isEqualTo(402);
        JsonNode payment = json(response);
        assertThat(payment.get("status").asString()).isEqualTo("DECLINED");
        assertThat(payment.get("attempts")).hasSize(1);
        JsonNode attempt = payment.get("attempts").get(0);
        assertThat(attempt.get("status").asString()).isEqualTo("HARD_DECLINED");
        assertThat(attempt.get("outcomeCategory").asString()).isEqualTo("HARD_DECLINE");
        assertThat(attempt.get("declineCode").asString()).isEqualTo("do_not_honor");

        assertThat(stats("PSP_B").get("authorizeRequests").asLong()).isZero();
        assertThat(stats("PSP_C").get("authorizeRequests").asLong()).isZero();
        assertThat(totalCaptures()).isZero();
    }

    @Test
    @DisplayName("Retryable failure (soft decline) fails over to the next PSP")
    void retryableFailureFailsOverToNextPsp() throws Exception {
        chaos("PSP_A", Map.of("softDeclineRate", 1.0));

        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(5_000, "INR", "424242", "tok_soft"));

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode attempts = json(response).get("attempts");
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("pspId").asString()).isEqualTo("PSP_A");
        assertThat(attempts.get(0).get("status").asString()).isEqualTo("FAILED_RETRYABLE");
        assertThat(attempts.get(0).get("outcomeCategory").asString()).isEqualTo("RETRYABLE_FAILURE");
        assertThat(attempts.get(1).get("pspId").asString()).isEqualTo("PSP_B");
        assertThat(attempts.get(1).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(json(response).get("winningAttemptId").asString())
                .isEqualTo(attempts.get(1).get("attemptId").asString());
        assertThat(totalCaptures()).isEqualTo(1);
    }

    @Test
    @DisplayName("Retryable failures stop after 2 failovers: 3 attempts, payment FAILED, nothing charged")
    void failoverIsCappedAtTwo() throws Exception {
        for (String psp : List.of("PSP_A", "PSP_B", "PSP_C")) {
            chaos(psp, Map.of("unavailableRate", 1.0));
        }

        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(5_000, "INR", "424242", "tok_down"));

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(json(response).get("status").asString()).isEqualTo("FAILED");
        assertThat(json(response).get("attempts")).hasSize(3);
        assertThat(totalCaptures()).isZero();
    }

    // ---------------------------------------------------------------------------------------------
    // M1 gate (3): AMBIGUOUS_TIMEOUT -> status inquiry; never double-charge
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Ambiguous timeout where PSP-A actually charged: status inquiry catches it, 0 failovers, 0 double charges")
    void ambiguousTimeoutWherePspActuallySucceeded() throws Exception {
        chaos("PSP_A", Map.of("timeoutDropRate", 1.0, "dropDelayMs", 3_000));

        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(49_900, "INR", "424242", "tok_ambiguous_captured"));

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode payment = json(response);
        assertThat(payment.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(payment.get("attempts")).hasSize(1);
        JsonNode attempt = payment.get("attempts").get(0);
        assertThat(attempt.get("pspId").asString()).isEqualTo("PSP_A");
        assertThat(attempt.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(attempt.get("outcomeCategory").asString()).isEqualTo("AMBIGUOUS_TIMEOUT");
        assertThat(attempt.get("pspTransactionId").asString()).startsWith("psp_a_tx_");

        assertThat(stats("PSP_A").get("statusInquiries").asLong()).isEqualTo(1);
        assertThat(stats("PSP_B").get("authorizeRequests").asLong()).isZero();
        assertThat(stats("PSP_C").get("authorizeRequests").asLong()).isZero();
        assertThat(totalCaptures()).isEqualTo(1);
    }

    @Test
    @DisplayName("Ambiguous timeout where PSP-A never received it: inquiry NOT_FOUND, safe failover to PSP-B")
    void ambiguousTimeoutWherePspNeverReceivedIt() throws Exception {
        chaos("PSP_A", Map.of("requestLossRate", 1.0, "dropDelayMs", 3_000));

        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(49_900, "INR", "424242", "tok_ambiguous_lost"));

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode payment = json(response);
        JsonNode attempts = payment.get("attempts");
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("pspId").asString()).isEqualTo("PSP_A");
        assertThat(attempts.get(0).get("status").asString()).isEqualTo("FAILED_RETRYABLE");
        assertThat(attempts.get(0).get("outcomeCategory").asString()).isEqualTo("AMBIGUOUS_TIMEOUT");
        assertThat(attempts.get(0).get("declineCode").asString()).isEqualTo("status_inquiry_not_found");
        assertThat(attempts.get(1).get("pspId").asString()).isEqualTo("PSP_B");
        assertThat(attempts.get(1).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(payment.get("winningAttemptId").asString()).isEqualTo(attempts.get(1).get("attemptId").asString());

        assertThat(stats("PSP_A").get("captures").asLong()).isZero();
        assertThat(stats("PSP_B").get("captures").asLong()).isEqualTo(1);
        assertThat(totalCaptures()).isEqualTo(1);
    }

    @Test
    @DisplayName("Ambiguous timeout where charge and status inquiry both fail: 202 + ATTEMPT_UNKNOWN persisted")
    void ambiguousTimeoutWhereInquiryAlsoFails() throws Exception {
        chaos("PSP_A", Map.of("timeoutDropRate", 1.0, "dropDelayMs", 3_000,
                "statusInquiryFailureRate", 1.0, "inquiryStallMs", 2_000));

        Instant before = Instant.now();
        HttpResponse<String> response = postPayment("merchant-1", "idem-" + UUID.randomUUID(),
                paymentBody(49_900, "INR", "424242", "tok_ambiguous_unknown"));

        assertThat(response.statusCode()).isEqualTo(202);
        JsonNode payment = json(response);
        assertThat(payment.get("status").asString()).isEqualTo("PENDING_RECONCILIATION");
        assertThat(payment.get("attempts")).hasSize(1);
        assertThat(payment.has("winningAttemptId")).isFalse();

        UUID paymentId = UUID.fromString(payment.get("paymentId").asString());
        Map<String, Object> row = jdbc.sql("""
                        SELECT status, outcome_category FROM payment_attempts WHERE payment_id = :id""")
                .param("id", paymentId).query().singleRow();
        assertThat(row.get("status")).isEqualTo("ATTEMPT_UNKNOWN");
        assertThat(row.get("outcome_category")).isEqualTo("AMBIGUOUS_TIMEOUT");
        Instant nextReconcileAt = jdbc.sql("SELECT next_reconcile_at FROM payment_attempts WHERE payment_id = :id")
                .param("id", paymentId).query(OffsetDateTime.class).single().toInstant();
        assertThat(nextReconcileAt).isAfter(before.plusSeconds(4));

        // Visible to the Milestone 2 SKIP LOCKED poller via the partial index.
        long reconcilable = jdbc.sql("""
                        SELECT count(*) FROM payment_attempts
                        WHERE status = 'ATTEMPT_UNKNOWN' AND payment_id = :id""")
                .param("id", paymentId).query(Long.class).single();
        assertThat(reconcilable).isEqualTo(1);

        // Money may have moved at PSP-A, so the orchestrator must NOT have tried anyone else.
        assertThat(stats("PSP_A").get("statusInquiries").asLong()).isEqualTo(1);
        assertThat(stats("PSP_B").get("authorizeRequests").asLong()).isZero();
        assertThat(stats("PSP_C").get("authorizeRequests").asLong()).isZero();
        assertThat(totalCaptures()).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------------------------
    // M1 gate (4): HikariCP active connections stay flat during a 2s PSP stall
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("HikariCP active connections stay flat while 40 payments wait on a ~2s PSP stall")
    void hikariStaysFlatDuringPspStall() throws Exception {
        long stallMs = 1_800; // just under the 2000ms read timeout, so every call still succeeds
        chaos("PSP_A", Map.of("baseLatencyMs", stallMs, "p99LatencyMs", stallMs));
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        int maxPoolSize = dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
        int payments = 40; // 4x the pool size: would starve the pool if a connection were held over HTTP

        record Sample(long atMs, int active, int waiting) {
        }
        ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
        AtomicBoolean sampling = new AtomicBoolean(true);
        long t0 = System.nanoTime();
        Thread sampler = Thread.ofVirtual().start(() -> {
            while (sampling.get()) {
                samples.add(new Sample((System.nanoTime() - t0) / 1_000_000, pool.getActiveConnections(),
                        pool.getThreadsAwaitingConnection()));
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });

        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < payments; i++) {
                String key = "stall-" + UUID.randomUUID();
                futures.add(exec.submit(() -> postPayment("merchant-stall", key,
                        paymentBody(1_000, "INR", "424242", "tok_stall"))));
            }
            for (Future<HttpResponse<String>> f : futures) {
                responses.add(f.get());
            }
        } finally {
            sampling.set(false);
            sampler.join();
        }

        assertThat(responses).allMatch(r -> r.statusCode() == 200);

        // Mid-stall window: every request has finished TX-1 and is waiting on the PSP.
        List<Sample> midStall = samples.stream()
                .filter(s -> s.atMs() >= 500 && s.atMs() <= stallMs - 300)
                .toList();
        assertThat(midStall).hasSizeGreaterThan(20);
        int peakActiveMidStall = midStall.stream().mapToInt(Sample::active).max().orElseThrow();
        int peakWaitingMidStall = midStall.stream().mapToInt(Sample::waiting).max().orElseThrow();
        int peakActiveOverall = samples.stream().mapToInt(Sample::active).max().orElseThrow();
        System.out.printf("Hikari during %dms PSP stall with %d in-flight payments: peak active mid-stall=%d, "
                        + "peak waiting mid-stall=%d, peak active overall=%d (pool size %d)%n",
                stallMs, payments, peakActiveMidStall, peakWaitingMidStall, peakActiveOverall, maxPoolSize);

        assertThat(peakActiveMidStall).as("connections held while waiting on the PSP").isLessThanOrEqualTo(1);
        assertThat(peakWaitingMidStall).as("threads starved for a connection mid-stall").isZero();
        assertThat(totalCaptures()).isEqualTo(payments);
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private HttpResponse<String> postPayment(String merchantId, String idempotencyKey, String body)
            throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-Merchant-Id", merchantId)
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build());
    }

    private static String paymentBody(long amountMinor, String currency, String cardBin, String cardToken) {
        return JSON.writeValueAsString(Map.of("amountMinor", amountMinor, "currency", currency,
                "cardBin", cardBin, "cardToken", cardToken));
    }

    private static void chaos(String pspId, Map<String, Object> profile) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos/" + pspId))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(profile)))
                .build());
        assertThat(r.statusCode()).isEqualTo(200);
    }

    private static JsonNode stats(String pspId) throws Exception {
        return json(send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos/" + pspId + "/stats")).GET().build()));
    }

    private static long totalCaptures() throws Exception {
        long total = 0;
        for (String psp : List.of("PSP_A", "PSP_B", "PSP_C")) {
            total += stats(psp).get("capturedNow").asLong();
        }
        return total;
    }

    private long attemptCount(UUID paymentId) {
        return jdbc.sql("SELECT count(*) FROM payment_attempts WHERE payment_id = :id")
                .param("id", paymentId).query(Long.class).single();
    }

    private String statusOf(UUID paymentId) {
        return jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", paymentId)
                .query(String.class).single();
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
