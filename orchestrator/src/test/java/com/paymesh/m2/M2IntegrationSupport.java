package com.paymesh.m2;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.paymesh.api.WebhookSignatureVerifier;
import com.paymesh.messaging.ConsumedEvent;
import com.paymesh.messaging.ConsumedEventLog;
import com.paymesh.simulator.PspSimulatorApplication;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.redpanda.RedpandaContainer;
import org.testcontainers.utility.MountableFile;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared real infrastructure for the Milestone 2 gates, started once per JVM on one Docker network:
 * PostgreSQL 18 ({@code wal_level=logical}), Redpanda, and Debezium Server running the repository's own
 * {@code infra/debezium/application.properties}. The orchestrator boots in-process (one Spring context
 * shared by every subclass) and the PSP simulator in its own in-process context, as in Milestone 1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "paymesh.messaging.enabled=true",
        "paymesh.messaging.group-id=paymesh-it",
        // Milestone 2 gates assume PSP_A first; the Milestone 3 suite overrides both of these.
        "paymesh.routing.default-strategy=STATIC",
        "paymesh.bandit.enabled=false",
        "paymesh.reconcile.initial-delay=500ms",
        "paymesh.reconcile.poll-interval=200ms",
        "paymesh.reconcile.lease=5s",
        "paymesh.reconcile.backoff=1s,1s,1s",
        "paymesh.refunds.lease=5s",
        "paymesh.refunds.sweep-interval=500ms",
        "paymesh.refunds.backoff=500ms",
        "spring.kafka.consumer.properties.metadata.max.age.ms=1000"})
public abstract class M2IntegrationSupport {

    public static final String DEBEZIUM_IMAGE =
            System.getProperty("paymesh.debezium.image", "quay.io/debezium/server:3.7.1.Final");
    public static final String REDPANDA_IMAGE = "redpandadata/redpanda:v26.3.2";

    static final Network NETWORK = Network.newNetwork();

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withDatabaseName("paymesh")
            .withUsername("paymesh")
            .withPassword("paymesh")
            .withCommand("postgres", "-c", "wal_level=logical", "-c", "max_slot_wal_keep_size=2GB");

    protected static final RedpandaContainer REDPANDA = new RedpandaContainer(REDPANDA_IMAGE)
            .withNetwork(NETWORK)
            .withNetworkAliases("redpanda")
            .withListener("redpanda:19092");

    static final GenericContainer<?> DEBEZIUM = new GenericContainer<>(DEBEZIUM_IMAGE)
            .withNetwork(NETWORK)
            .withNetworkAliases("debezium")
            .withCopyFileToContainer(MountableFile.forHostPath(repoRoot().resolve("infra/debezium/application.properties")),
                    "/debezium/config/application.properties")
            // Same file as docker compose; only the broker address and the heartbeat cadence differ here.
            .withEnv("DEBEZIUM_SINK_KAFKA_PRODUCER_BOOTSTRAP_SERVERS", "redpanda:19092")
            .withEnv("DEBEZIUM_SOURCE_HEARTBEAT_INTERVAL_MS", "1000")
            // Same as compose: keep the image's OTel agent from overwriting the outbox traceparent header.
            .withEnv("OTEL_ENABLED", "false")
            .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("debezium")).withSeparateOutputStreams())
            .withExposedPorts(8080)
            // Ready = Quarkus readiness probe is UP *and* the connector has opened the replication stream
            // ("Processing messages"), so no outbox INSERT written after startup can be missed.
            .waitingFor(new WaitAllStrategy(WaitAllStrategy.Mode.WITH_MAXIMUM_OUTER_TIMEOUT)
                    .withStrategy(Wait.forHttp("/q/health/ready").forPort(8080).forStatusCode(200))
                    .withStrategy(Wait.forLogMessage(".*Processing messages.*", 1))
                    .withStartupTimeout(Duration.ofMinutes(3)));

    protected static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    protected static final JsonMapper JSON = JsonMapper.builder().build();
    protected static final List<String> PSPS = List.of("PSP_A", "PSP_B", "PSP_C");

    private static ConfigurableApplicationContext simulator;
    protected static String simulatorUrl;

    static {
        POSTGRES.start();
        // Debezium's filtered publication needs public.outbox_events to exist before it connects.
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").load().migrate();
        REDPANDA.start();
        DEBEZIUM.start();
        simulator = PspSimulatorApplication.start(
                "--server.port=0",
                "--spring.autoconfigure.exclude="
                        + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
                        + "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
                "--spring.jmx.enabled=false",
                "--management.tracing.enabled=false");
        simulatorUrl = "http://localhost:" + simulator.getEnvironment().getProperty("local.server.port");
    }

    static Path repoRoot() {
        return Path.of(System.getProperty("paymesh.repo.root", "..")).toAbsolutePath().normalize();
    }

    @DynamicPropertySource
    static void wireInfrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", REDPANDA::getBootstrapServers);
        registry.add("paymesh.psp.base-url", () -> simulatorUrl);
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected JdbcClient jdbc;

    @Autowired
    protected ConsumedEventLog consumed;

    @Autowired
    protected MeterRegistry meters;

    @BeforeEach
    void resetSimulator() throws Exception {
        send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos")).DELETE().build());
        for (String psp : PSPS) {
            chaos(psp, Map.of()); // healthy, webhooks pointed at this orchestrator
        }
    }

    // ------------------------------------------------------------------ orchestrator API

    protected HttpResponse<String> postPayment(String idempotencyKey, long amountMinor, String traceparent)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/v1/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-Merchant-Id", "merchant-m2")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "amountMinor", amountMinor, "currency", "INR", "cardBin", "424242",
                        "cardToken", "tok_" + idempotencyKey))));
        if (traceparent != null) {
            b.header("traceparent", traceparent);
        }
        return send(b.build());
    }

    protected HttpResponse<String> postPayment(long amountMinor) throws Exception {
        return postPayment("m2-" + UUID.randomUUID(), amountMinor, null);
    }

    protected HttpResponse<String> postWebhook(String pspId, byte[] body, String signature) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + "/v1/webhooks/" + pspId))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (signature != null) {
            b.header("X-Signature", signature);
        }
        return send(b.build());
    }

    protected static String sign(String pspId, byte[] body) {
        return WebhookSignatureVerifier.signHex("dev-webhook-secret-" + pspId.toLowerCase().replace("_", "-"), body);
    }

    protected String base() {
        return "http://localhost:" + port;
    }

    // ------------------------------------------------------------------ simulator API

    /** PUT /chaos/{psp}; webhooks go to this orchestrator unless the profile says otherwise. */
    protected void chaos(String pspId, Map<String, Object> profile) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(profile);
        body.putIfAbsent("webhookUrl", base() + "/v1/webhooks/" + pspId);
        body.putIfAbsent("baseLatencyMs", 5);
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos/" + pspId))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build());
        assertThat(r.statusCode()).isEqualTo(200);
    }

    protected JsonNode emitWebhook(String pspId, Map<String, Object> request) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos/" + pspId + "/emit-webhook"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                .build());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r);
    }

    protected static JsonNode stats(String pspId) throws Exception {
        return json(send(HttpRequest.newBuilder(URI.create(simulatorUrl + "/chaos/" + pspId + "/stats")).GET().build()));
    }

    // ------------------------------------------------------------------ DB / consumer helpers

    protected String paymentStatus(UUID paymentId) {
        return jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", paymentId).query(String.class).single();
    }

    protected List<Map<String, Object>> attempts(UUID paymentId) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE payment_id = :id ORDER BY attempt_number")
                .param("id", paymentId).query().listOfRows();
    }

    protected long outboxRows() {
        return jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single();
    }

    protected List<ConsumedEvent> consumedFor(UUID paymentId) {
        return consumed.matching(e -> paymentId.toString().equals(e.key()));
    }

    protected double counterSum(String name) {
        return meters.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    protected static List<UUID> uuids(List<HttpResponse<String>> responses) {
        List<UUID> out = new ArrayList<>();
        responses.forEach(r -> out.add(UUID.fromString(json(r).get("paymentId").asString())));
        return out;
    }

    protected static HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    protected static JsonNode json(HttpResponse<String> response) {
        return JSON.readTree(response.body());
    }
}
