package com.paymesh.psp;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Braintree Sandbox adapter calling Braintree's GraphQL API directly ({@code /graphql})
 * with Basic Auth ({@code publicKey:privateKey}) and zero extra SDK dependencies.
 */
@Component
public class BraintreeSandboxAdapter implements PspAdapter {

    private static final Logger log = LoggerFactory.getLogger(BraintreeSandboxAdapter.class);

    private static final Set<String> CAPTURED_STATUSES = Set.of(
            "SUBMITTED_FOR_SETTLEMENT", "SETTLING", "SETTLED", "AUTHORIZED"
    );

    private static final String CHARGE_MUTATION = """
            mutation ChargePaymentMethod($input: ChargePaymentMethodInput!) {
              chargePaymentMethod(input: $input) {
                transaction {
                  id
                  status
                  processorResponse {
                    legacyCode
                    message
                  }
                }
              }
            }
            """;

    private static final String INQUIRE_QUERY = """
            query InquireTransaction($id: ID!) {
              node(id: $id) {
                ... on Transaction {
                  id
                  status
                  processorResponse {
                    legacyCode
                  }
                }
              }
            }
            """;

    private static final String REVERSE_MUTATION = """
            mutation ReverseTransaction($input: ReverseTransactionInput!) {
              reverseTransaction(input: $input) {
                reversal {
                  ... on Transaction { id status }
                  ... on Refund { id status }
                }
              }
            }
            """;

    private final BraintreeProperties props;
    private final JsonMapper json;
    private final RestClient authorizeClient;
    private final RestClient inquiryClient;
    private final Map<String, String> attemptToTxId = new ConcurrentHashMap<>();

    public BraintreeSandboxAdapter(RestClient.Builder builder, BraintreeProperties props, JsonMapper json) {
        this.props = props;
        this.json = json;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(props.connectTimeout())
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.authorizeClient = builder.clone()
                .baseUrl(props.baseUrl())
                .requestFactory(factory(httpClient, props.readTimeout()))
                .build();
        this.inquiryClient = builder.clone()
                .baseUrl(props.baseUrl())
                .requestFactory(factory(httpClient, props.statusInquiryTimeout()))
                .build();
    }

    @Override
    public String providerType() {
        return "braintree";
    }

    private static JdkClientHttpRequestFactory factory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    @Override
    public PspCallResult authorize(PspId psp, String pspAttemptKey, PspClient.AuthorizePayload payload) {
        long start = System.nanoTime();
        String nonce = resolveNonce(payload.cardToken());
        String amount = resolveAmount(payload.cardToken(), payload.amountMinor());

        Map<String, Object> txInput = new LinkedHashMap<>();
        txInput.put("amount", amount);
        txInput.put("orderId", truncate(pspAttemptKey, 255));

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("paymentMethodId", nonce);
        input.put("transaction", txInput);

        Map<String, Object> gqlBody = Map.of(
                "query", CHARGE_MUTATION,
                "variables", Map.of("input", input)
        );

        try {
            return authorizeClient.post()
                    .uri("/graphql")
                    .header(HttpHeaders.AUTHORIZATION, basicAuth())
                    .header("Braintree-Version", props.apiVersion())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(gqlBody)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        return mapChargeResponse(psp, pspAttemptKey, status, root, elapsedMs(start));
                    });
        } catch (RuntimeException e) {
            return PspCallResult.failure(e, elapsedMs(start));
        }
    }

    @Override
    public StatusInquiryResult inquire(PspId psp, String pspAttemptKey) {
        String txId = attemptToTxId.get(pspAttemptKey);
        if (txId == null) {
            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
        }
        Map<String, Object> gqlBody = Map.of(
                "query", INQUIRE_QUERY,
                "variables", Map.of("id", txId)
        );
        try {
            return inquiryClient.post()
                    .uri("/graphql")
                    .header(HttpHeaders.AUTHORIZATION, basicAuth())
                    .header("Braintree-Version", props.apiVersion())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(gqlBody)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() != 200) {
                            return StatusInquiryResult.unknown();
                        }
                        JsonNode root = readJson(response);
                        JsonNode node = root == null ? null : root.path("data").path("node");
                        if (node == null || node.isMissingNode() || node.isNull()) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
                        }
                        String txStatus = textOrNull(node, "status");
                        if (txStatus != null && CAPTURED_STATUSES.contains(txStatus)) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.CAPTURED, txId, null);
                        }
                        if ("PROCESSOR_DECLINED".equals(txStatus) || "GATEWAY_REJECTED".equals(txStatus) || "FAILED".equals(txStatus)) {
                            String code = textOrNull(node.path("processorResponse"), "legacyCode");
                            boolean soft = isSoftCode(code);
                            return new StatusInquiryResult(
                                    soft ? StatusInquiryResult.Status.FAILED : StatusInquiryResult.Status.HARD_DECLINED,
                                    txId,
                                    code == null ? txStatus : "bt_" + code);
                        }
                        return StatusInquiryResult.unknown();
                    });
        } catch (RuntimeException e) {
            log.warn("Braintree inquiry failed for key={}: {}", pspAttemptKey, e.getMessage());
            return StatusInquiryResult.unknown();
        }
    }

    @Override
    public PspClient.RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
        String txId = attemptToTxId.get(pspAttemptKey);
        if (txId == null || txId.isBlank()) {
            return new PspClient.RefundResult(false, 404, null, "braintree_tx_not_found");
        }
        Map<String, Object> gqlBody = Map.of(
                "query", REVERSE_MUTATION,
                "variables", Map.of("input", Map.of("transactionId", txId))
        );
        try {
            return authorizeClient.post()
                    .uri("/graphql")
                    .header(HttpHeaders.AUTHORIZATION, basicAuth())
                    .header("Braintree-Version", props.apiVersion())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(gqlBody)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        JsonNode reversal = root == null ? null : root.path("data").path("reverseTransaction").path("reversal");
                        String revId = textOrNull(reversal, "id");
                        boolean ok = status == 200 && revId != null;
                        String err = ok ? null : firstGraphqlError(root, "http_" + status);
                        return new PspClient.RefundResult(ok, status, revId, err);
                    });
        } catch (RuntimeException e) {
            return new PspClient.RefundResult(false, -1, null, e.getClass().getSimpleName());
        }
    }

    private PspCallResult mapChargeResponse(PspId psp, String pspAttemptKey, int httpStatus, JsonNode root, long elapsedMs) {
        if (httpStatus != 200 || root == null) {
            return PspCallResult.response(httpStatus, null, elapsedMs);
        }
        JsonNode tx = root.path("data").path("chargePaymentMethod").path("transaction");
        if (tx != null && !tx.isMissingNode() && !tx.isNull()) {
            String txId = textOrNull(tx, "id");
            String txStatus = textOrNull(tx, "status");
            if (txId != null) {
                attemptToTxId.put(pspAttemptKey, txId);
            }
            if (txStatus != null && CAPTURED_STATUSES.contains(txStatus)) {
                return PspCallResult.response(200,
                        new PspAuthorizeResponse(psp.name(), pspAttemptKey, txId, "CAPTURED", null, null),
                        elapsedMs);
            }
            String legacyCode = textOrNull(tx.path("processorResponse"), "legacyCode");
            String declineCode = legacyCode != null ? "bt_" + legacyCode : (txStatus == null ? "bt_declined" : txStatus.toLowerCase(Locale.ROOT));
            String declineType = isSoftCode(legacyCode) ? "SOFT" : "HARD";
            return PspCallResult.response(402,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, txId, "DECLINED", declineType, declineCode),
                    elapsedMs);
        }

        // GraphQL errors (e.g. invalid nonce / validation)
        String errMsg = firstGraphqlError(root, "braintree_error");
        return PspCallResult.response(402,
                new PspAuthorizeResponse(psp.name(), pspAttemptKey, null, "DECLINED", "HARD", errMsg),
                elapsedMs);
    }

    /**
     * Maps PayMesh tokens to Braintree sandbox nonces.
     * Note: {@code tok_failover_a} stays valid on Braintree so PayPal -> Braintree failover succeeds!
     */
    static String resolveNonce(String cardToken) {
        if (cardToken == null || cardToken.isBlank()) {
            return "fake-valid-nonce";
        }
        String t = cardToken.trim();
        if (t.startsWith("fake-")) {
            return t;
        }
        return switch (t.toLowerCase(Locale.ROOT)) {
            case "tok_decline", "tok_hard_decline", "tok_insufficient", "card_declined" ->
                    "fake-processor-declined-visa-nonce";
            case "tok_mastercard" -> "fake-valid-mastercard-nonce";
            default -> "fake-valid-nonce";
        };
    }

    /**
     * Braintree sandbox triggers specific processor responses by amount:
     * {@code 3000.00} simulates 3000 Processor Network Unavailable (soft decline -> failover to Square PSP_C!).
     */
    static String resolveAmount(String cardToken, long amountMinor) {
        if (cardToken != null && ("tok_failover_ab".equalsIgnoreCase(cardToken.trim())
                || "tok_bt_soft_decline".equalsIgnoreCase(cardToken.trim()))) {
            return "3000.00";
        }
        long safe = Math.max(100, Math.min(amountMinor, 199_900)); // stay under 2000.00 Braintree decline range
        return String.format(Locale.US, "%.2f", safe / 100.0);
    }

    private static boolean isSoftCode(String legacyCode) {
        if (legacyCode == null) return false;
        return legacyCode.startsWith("3") || "2046".equals(legacyCode); // 3000 = processor unavailable
    }

    private String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString(
                (props.publicKey() + ":" + props.privateKey()).getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode readJson(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            byte[] bytes = response.getBody().readAllBytes();
            return bytes.length == 0 ? null : json.readTree(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstGraphqlError(JsonNode root, String fallback) {
        if (root == null) return fallback;
        JsonNode errors = root.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            String code = textOrNull(errors.get(0).path("extensions"), "legacyCode");
            if (code != null) return "bt_" + code;
            String msg = textOrNull(errors.get(0), "message");
            if (msg != null) return truncate(msg, 64);
        }
        return fallback;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
