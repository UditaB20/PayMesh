package com.paymesh.psp;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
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
 * Square Sandbox adapter ({@code POST /v2/payments}, {@code GET /v2/payments/{id}}, {@code POST /v2/refunds})
 * using Spring Boot 4's built-in {@link RestClient} and zero extra dependencies.
 */
@Component
public class SquareSandboxAdapter implements PspAdapter {

    private static final Logger log = LoggerFactory.getLogger(SquareSandboxAdapter.class);
    private static final Set<String> SOFT_ERROR_CODES = Set.of(
            "TEMPORARY_ERROR", "INTERNAL_SERVER_ERROR", "SERVICE_UNAVAILABLE", "GATEWAY_TIMEOUT"
    );

    private final SquareProperties props;
    private final JsonMapper json;
    private final RestClient authorizeClient;
    private final RestClient inquiryClient;
    private final Map<String, String> attemptToPaymentId = new ConcurrentHashMap<>();

    public SquareSandboxAdapter(RestClient.Builder builder, SquareProperties props, JsonMapper json) {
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
        return "square";
    }

    private static JdkClientHttpRequestFactory factory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    @Override
    public PspCallResult authorize(PspId psp, String pspAttemptKey, PspClient.AuthorizePayload payload) {
        long start = System.nanoTime();
        String currency = resolveCurrency(payload.currency());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", squareKey(pspAttemptKey, 45));
        body.put("source_id", resolveSourceId(payload.cardToken()));
        body.put("location_id", props.locationId());
        body.put("autocomplete", true);
        body.put("reference_id", squareKey(pspAttemptKey, 40));
        body.put("amount_money", Map.of(
                "amount", Math.max(100, payload.amountMinor()),
                "currency", currency
        ));

        try {
            return authorizeClient.post()
                    .uri("/v2/payments")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.accessToken())
                    .header("Square-Version", props.apiVersion())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        return mapPaymentResponse(psp, pspAttemptKey, status, root, elapsedMs(start));
                    });
        } catch (RuntimeException e) {
            return PspCallResult.failure(e, elapsedMs(start));
        }
    }

    @Override
    public StatusInquiryResult inquire(PspId psp, String pspAttemptKey) {
        String paymentId = attemptToPaymentId.get(pspAttemptKey);
        if (paymentId == null) {
            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
        }
        try {
            return inquiryClient.get()
                    .uri("/v2/payments/{id}", paymentId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.accessToken())
                    .header("Square-Version", props.apiVersion())
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 404) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
                        }
                        if (status < 200 || status >= 300) {
                            return StatusInquiryResult.unknown();
                        }
                        JsonNode root = readJson(response);
                        JsonNode payment = root == null ? null : root.path("payment");
                        String payStatus = textOrNull(payment, "status");
                        if ("COMPLETED".equals(payStatus) || "APPROVED".equals(payStatus)) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.CAPTURED, paymentId, null);
                        }
                        if ("FAILED".equals(payStatus) || "CANCELED".equals(payStatus)) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.HARD_DECLINED, paymentId, "square_" + payStatus);
                        }
                        return StatusInquiryResult.unknown();
                    });
        } catch (RuntimeException e) {
            log.warn("Square inquiry failed for key={}: {}", pspAttemptKey, e.getMessage());
            return StatusInquiryResult.unknown();
        }
    }

    @Override
    public PspClient.RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
        String paymentId = attemptToPaymentId.get(pspAttemptKey);
        if (paymentId == null || paymentId.isBlank()) {
            return new PspClient.RefundResult(false, 404, null, "square_payment_not_found");
        }
        Map<String, Object> body = Map.of(
                "idempotency_key", squareKey(idempotencyKey, 45),
                "payment_id", paymentId,
                "amount_money", Map.of(
                        "amount", Math.max(100, amountMinor),
                        "currency", props.fallbackCurrency().toUpperCase(Locale.ROOT)
                )
        );
        try {
            return authorizeClient.post()
                    .uri("/v2/refunds")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + props.accessToken())
                    .header("Square-Version", props.apiVersion())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        JsonNode refund = root == null ? null : root.path("refund");
                        String refundId = textOrNull(refund, "id");
                        String refundStatus = textOrNull(refund, "status");
                        boolean ok = status >= 200 && status < 300
                                && ("COMPLETED".equals(refundStatus) || "PENDING".equals(refundStatus));
                        String err = ok ? null : firstErrorCode(root, "http_" + status);
                        return new PspClient.RefundResult(ok, status, refundId, err);
                    });
        } catch (RuntimeException e) {
            return new PspClient.RefundResult(false, -1, null, e.getClass().getSimpleName());
        }
    }

    private PspCallResult mapPaymentResponse(PspId psp, String pspAttemptKey, int httpStatus, JsonNode root, long elapsedMs) {
        if (httpStatus >= 200 && httpStatus < 300 && root != null) {
            JsonNode payment = root.path("payment");
            String paymentId = textOrNull(payment, "id");
            String payStatus = textOrNull(payment, "status");
            if (paymentId != null) {
                attemptToPaymentId.put(pspAttemptKey, paymentId);
            }
            if ("COMPLETED".equals(payStatus) || "APPROVED".equals(payStatus)) {
                return PspCallResult.response(200,
                        new PspAuthorizeResponse(psp.name(), pspAttemptKey, paymentId, "CAPTURED", null, null),
                        elapsedMs);
            }
            return PspCallResult.response(httpStatus,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, paymentId, payStatus, null, null),
                    elapsedMs);
        }

        if (httpStatus == 400 || httpStatus == 402) {
            String code = firstErrorCode(root, "square_declined");
            String declineType = SOFT_ERROR_CODES.contains(code) ? "SOFT" : "HARD";
            return PspCallResult.response(402,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, null, "DECLINED", declineType, code),
                    elapsedMs);
        }

        return PspCallResult.response(httpStatus, null, elapsedMs);
    }

    static String resolveSourceId(String cardToken) {
        if (cardToken == null || cardToken.isBlank()) {
            return "cnon:card-nonce-ok";
        }
        String t = cardToken.trim();
        if (t.startsWith("cnon:")) {
            return t;
        }
        return switch (t.toLowerCase(Locale.ROOT)) {
            case "tok_decline", "tok_hard_decline", "card_declined" -> "cnon:card-nonce-rejected-cvv";
            case "tok_expired" -> "cnon:card-nonce-rejected-expiration";
            case "tok_insufficient" -> "cnon:card-nonce-rejected-postalcode";
            default -> "cnon:card-nonce-ok";
        };
    }

    private String resolveCurrency(String requestedCurrency) {
        if (requestedCurrency == null || requestedCurrency.isBlank() || "INR".equalsIgnoreCase(requestedCurrency)) {
            return props.fallbackCurrency().toUpperCase(Locale.ROOT);
        }
        return requestedCurrency.trim().toUpperCase(Locale.ROOT);
    }

    /** Square caps idempotency_key at 45 chars and reference_id at 40 chars. */
    private static String squareKey(String raw, int maxLen) {
        if (raw.length() <= maxLen) {
            return raw;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return hex.substring(0, Math.min(maxLen, hex.length()));
        } catch (NoSuchAlgorithmException e) {
            return raw.substring(0, maxLen);
        }
    }

    private JsonNode readJson(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            byte[] bytes = response.getBody().readAllBytes();
            return bytes.length == 0 ? null : json.readTree(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstErrorCode(JsonNode root, String fallback) {
        if (root == null) return fallback;
        JsonNode errors = root.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            String code = textOrNull(errors.get(0), "code");
            if (code != null) return code;
        }
        return fallback;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
