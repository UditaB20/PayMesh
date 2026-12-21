package com.paymesh.m3;

import java.net.URI;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.paymesh.m2.M2IntegrationSupport;
import com.paymesh.resilience.PspCircuitBreakers;
import com.paymesh.routing.bandit.BanditStore;
import io.micrometer.core.instrument.Counter;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.GenericContainer;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Milestone 3 gates: the Milestone 2 stack (Postgres 18, Redpanda, Debezium Server 3.7.1, in-process PSP
 * simulator) plus Redis 7. The bandit learns only from {@code payment.attempt.telemetry} as it arrives
 * through Debezium and Redpanda, exactly as in production.
 *
 * <p>Only the time scales are shrunk so the gates run in seconds: the decay time unit is 3s instead of 10s
 * (same formula and factor; the gates send ~5 payments/s, so this keeps a comparable amount of evidence per
 * decay interval), and an OPEN breaker waits 2s instead of 10s.
 */
@TestPropertySource(properties = {
        "paymesh.routing.default-strategy=DISCOUNTED_CTX_TS",
        "paymesh.bandit.enabled=true",
        "paymesh.bandit.decay-interval=3s",
        // Its own audit group: the cached Milestone 2 context keeps consuming with paymesh-it.
        "paymesh.messaging.group-id=paymesh-it-m3",
        "paymesh.bandit.group-id=paymesh-bandit-it",
        "paymesh.breakers.wait-duration-in-open-state=2s",
        "logging.level.com.paymesh.routing.bandit=DEBUG"})
public abstract class M3IntegrationSupport extends M2IntegrationSupport {

    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void wireRedis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    protected BanditStore bandit;

    @Autowired
    protected PspCircuitBreakers breakers;

    @Autowired
    protected StringRedisTemplate redis;

    @BeforeEach
    void resetRoutingState() throws Exception {
        // Telemetry still trailing in from the previous test would land after the reset, pollute this test's
        // posteriors and inflate the bandit update counters it waits on. Drain it first.
        awaitBanditQuiet(0);
        HttpResponse<String> r = admin("POST", "/reset-routing-state", null);
        assertThat(r.statusCode()).isEqualTo(200);
        setStrategy("DISCOUNTED_CTX_TS");
    }

    protected HttpResponse<String> admin(String method, String path, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/v1/admin" + path))
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10));
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return send(b.build());
    }

    protected void setStrategy(String strategy) throws Exception {
        HttpResponse<String> r = admin("PUT", "/routing-strategy", Map.of("strategy", strategy));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    /** One payment for {@code cardBin}; returns its id. */
    protected UUID pay(String cardBin) throws Exception {
        String key = "m3-" + UUID.randomUUID();
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(base() + "/v1/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header("X-Merchant-Id", "merchant-m3")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "amountMinor", 1000, "currency", "INR", "cardBin", cardBin, "cardToken", "tok_" + key))))
                .build());
        assertThat(r.statusCode()).as(r.body()).isIn(200, 202, 402, 502);
        return UUID.fromString(json(r).get("paymentId").asString());
    }

    /** Runs the calls with the given parallelism and returns the results in submission order. */
    protected static <T> List<T> parallel(int threads, List<Callable<T>> calls) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> c : calls) {
                futures.add(pool.submit(c));
            }
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get());
            }
            return out;
        }
    }

    /** PSP that served attempt #1 of the payment (the router's first choice). */
    protected String firstPsp(UUID paymentId) {
        return jdbc.sql("SELECT psp_id FROM payment_attempts WHERE payment_id = :id AND attempt_number = 1")
                .param("id", paymentId).query(String.class).single();
    }

    protected double banditUpdates(String result) {
        return meters.find("paymesh_bandit_updates_total").tag("result", result).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    /** First observations of attempts (applied or ignored as hard declines); redeliveries and duplicates excluded. */
    protected double banditUpdatesTotal() {
        return banditUpdates("UPDATED") + banditUpdates("IGNORED");
    }

    protected long attemptCount(List<UUID> paymentIds) {
        return paymentIds.stream().mapToLong(id -> attempts(id).size()).sum();
    }

    /** Waits until the bandit consumer has seen the first observation of {@code expected} attempts in total. */
    protected void awaitBanditObservations(double expected) {
        try {
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                    .until(() -> banditUpdatesTotal() >= expected);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("bandit observations: expected " + expected + ", UPDATED=" + banditUpdates("UPDATED")
                    + " IGNORED=" + banditUpdates("IGNORED") + " DUPLICATE=" + banditUpdates("DUPLICATE")
                    + " SKIPPED=" + banditUpdates("SKIPPED"), e);
        }
    }

    /**
     * Waits until at least {@code expected} first observations were applied and the bandit consumer has been
     * idle for a second (late telemetry from earlier tests is drained too).
     */
    protected void awaitBanditQuiet(double expected) {
        awaitBanditObservations(expected);
        awaitBanditCaughtUp();
        double[] last = {-1};
        long[] since = {System.nanoTime()};
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).until(() -> {
            double now = banditUpdatesTotal() + banditUpdates("DUPLICATE") + banditUpdates("SKIPPED");
            if (now != last[0]) {
                last[0] = now;
                since[0] = System.nanoTime();
                return false;
            }
            return System.nanoTime() - since[0] > 1_000_000_000L;
        });
    }

    /**
     * Waits until the bandit consumer group has committed up to the end of the telemetry topic. The shared
     * Redpanda holds telemetry from earlier test classes, and a fresh consumer replays it from the earliest
     * offset; without this wait that backlog could land after a reset and pollute the next experiment.
     */
    private static final String TELEMETRY_TOPIC = "paymesh.payment.attempt.telemetry";

    protected void awaitBanditCaughtUp() {
        try (Admin kafka = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, REDPANDA.getBootstrapServers()))) {
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200)).ignoreExceptions().until(() -> {
                Map<TopicPartition, OffsetAndMetadata> committed = kafka
                        .listConsumerGroupOffsets("paymesh-bandit-it").partitionsToOffsetAndMetadata().get();
                List<TopicPartition> partitions = kafka.describeTopics(List.of(TELEMETRY_TOPIC)).allTopicNames().get()
                        .get(TELEMETRY_TOPIC).partitions().stream()
                        .map(p -> new TopicPartition(TELEMETRY_TOPIC, p.partition())).toList();
                Map<TopicPartition, OffsetSpec> latest = new java.util.HashMap<>();
                partitions.forEach(tp -> latest.put(tp, OffsetSpec.latest()));
                var ends = kafka.listOffsets(latest).all().get();
                return partitions.stream().allMatch(tp -> {
                    long end = ends.get(tp).offset();
                    OffsetAndMetadata c = committed.get(tp);
                    return end == 0 || (c != null && c.offset() >= end);
                });
            });
        }
    }

    protected Map<Object, Object> hash(String key) {
        return redis.opsForHash().entries(key);
    }

    protected JsonNode banditState() throws Exception {
        return json(admin("GET", "/bandit-state", null));
    }
}
