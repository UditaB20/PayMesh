package com.paymesh.psp;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PayPal Developer Sandbox adapter ({@code POST /v2/checkout/orders} single-step card capture).
 */
@Component
public class PayPalSandboxAdapter implements PspAdapter {

    private static final Logger log = LoggerFactory.getLogger(PayPalSandboxAdapter.class);
    private static final Set<String> SOFT_PROCESSOR_CODES = Set.of("5100", "9100", "9600");

    private final PayPalProperties props;
    private final JsonMapper json;
    private final RestClient authorizeClient;
    private final RestClient inquiryClient;

    private final Object tokenLock = new Object();
    private volatile String cachedToken;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;

    private final Map<String, String> attemptToOrderId = new ConcurrentHashMap<>();
    private final Map<String, String> attemptToCaptureId = new ConcurrentHashMap<>();

    public PayPalSandboxAdapter(RestClient.Builder builder, PayPalProperties props, JsonMapper json) {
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
        return "paypal";
    }

    private static JdkClientHttpRequestFactory factory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    @Override
    public PspCallResult authorize(PspId psp, String pspAttemptKey, PspClient.AuthorizePayload payload) {
        long start = System.nanoTime();
        try {
            String token = getAccessToken();
            String currency = resolveCurrency(payload.currency());
            String value = formatAmount(payload.amountMinor());
            CardInput card = resolveTestCard(payload.cardToken(), payload.cardBin());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("intent", "CAPTURE");
            body.put("purchase_units", List.of(Map.of(
                    "reference_id", pspAttemptKey,
                    "amount", Map.of("currency_code", currency, "value", value)
            )));
            body.put("payment_source", Map.of(
                    "card", Map.of(
                            "number", card.number(),
                            "expiry", "2028-12",
                            "security_code", "123",
                            "name", card.holderName()
                    )
            ));

            var req = authorizeClient.post()
                    .uri("/v2/checkout/orders")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .header("PayPal-Request-Id", pspAttemptKey)
                    .contentType(MediaType.APPLICATION_JSON);

            String mockCode = resolveMockError(payload.cardToken());
            if (mockCode != null) {
                req = req.header("PayPal-Mock-Response",
                        "{\"mock_application_codes\":\"" + mockCode + "\"}");
            }

            return req.body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        return mapOrderResponse(psp, pspAttemptKey, status, root, elapsedMs(start));
                    });
        } catch (RuntimeException e) {
            return PspCallResult.failure(e, elapsedMs(start));
        }
    }

    @Override
    public StatusInquiryResult inquire(PspId psp, String pspAttemptKey) {
        String orderId = attemptToOrderId.get(pspAttemptKey);
        if (orderId == null) {
            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
        }
        try {
            String token = getAccessToken();
            return inquiryClient.get()
                    .uri("/v2/checkout/orders/{id}", orderId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 404) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.NOT_FOUND, null, null);
                        }
                        if (status < 200 || status >= 300) {
                            return StatusInquiryResult.unknown();
                        }
                        JsonNode root = readJson(response);
                        JsonNode capture = firstCapture(root);
                        String captureStatus = textOrNull(capture, "status");
                        String captureId = textOrNull(capture, "id");
                        if ("COMPLETED".equals(captureStatus)) {
                            return new StatusInquiryResult(StatusInquiryResult.Status.CAPTURED, captureId, null);
                        }
                        if ("DECLINED".equals(captureStatus)) {
                            String code = textOrNull(capture.path("processor_response"), "response_code");
                            boolean soft = isSoftProcessorCode(code);
                            return new StatusInquiryResult(
                                    soft ? StatusInquiryResult.Status.FAILED : StatusInquiryResult.Status.HARD_DECLINED,
                                    captureId,
                                    code == null ? "paypal_declined" : "paypal_" + code);
                        }
                        return StatusInquiryResult.unknown();
                    });
        } catch (RuntimeException e) {
            log.warn("PayPal inquiry failed for key={}: {}", pspAttemptKey, e.getMessage());
            return StatusInquiryResult.unknown();
        }
    }

    @Override
    public PspClient.RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
        String captureId = attemptToCaptureId.get(pspAttemptKey);
        if (captureId == null || captureId.isBlank()) {
            return new PspClient.RefundResult(false, 404, null, "capture_id_not_found");
        }
        try {
            String token = getAccessToken();
            Map<String, Object> body = amountMinor > 0
                    ? Map.of("amount", Map.of("currency_code", props.fallbackCurrency(), "value", formatAmount(amountMinor)))
                    : Map.of();

            return authorizeClient.post()
                    .uri("/v2/payments/captures/{captureId}/refund", captureId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .header("PayPal-Request-Id", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode root = readJson(response);
                        String refundId = textOrNull(root, "id");
                        String refundStatus = textOrNull(root, "status");
                        boolean ok = status >= 200 && status < 300
                                && ("COMPLETED".equals(refundStatus) || "PENDING".equals(refundStatus));
                        String error = ok ? null : firstNonBlank(textOrNull(root, "message"), "http_" + status);
                        return new PspClient.RefundResult(ok, status, refundId, error);
                    });
        } catch (RuntimeException e) {
            return new PspClient.RefundResult(false, -1, null, e.getClass().getSimpleName());
        }
    }

    private PspCallResult mapOrderResponse(PspId psp, String pspAttemptKey, int httpStatus, JsonNode root, long elapsedMs) {
        if (httpStatus >= 200 && httpStatus < 300 && root != null) {
            String orderId = textOrNull(root, "id");
            if (orderId != null) {
                attemptToOrderId.put(pspAttemptKey, orderId);
            }
            JsonNode capture = firstCapture(root);
            String captureId = firstNonBlank(textOrNull(capture, "id"), orderId);
            String captureStatus = textOrNull(capture, "status");
            String orderStatus = textOrNull(root, "status");

            if ("COMPLETED".equals(captureStatus) || ("COMPLETED".equals(orderStatus) && capture == null)) {
                if (captureId != null) {
                    attemptToCaptureId.put(pspAttemptKey, captureId);
                }
                return PspCallResult.response(200,
                        new PspAuthorizeResponse(psp.name(), pspAttemptKey, captureId, "CAPTURED", null, null),
                        elapsedMs);
            }
            if ("DECLINED".equals(captureStatus)) {
                String procCode = firstNonBlank(
                        textOrNull(capture.path("processor_response"), "response_code"),
                        "declined");
                String declineType = isSoftProcessorCode(procCode) ? "SOFT" : "HARD";
                return PspCallResult.response(402,
                        new PspAuthorizeResponse(psp.name(), pspAttemptKey, captureId, "DECLINED", declineType, "paypal_" + procCode),
                        elapsedMs);
            }
            return PspCallResult.response(httpStatus,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, captureId,
                            firstNonBlank(captureStatus, orderStatus), null, null),
                    elapsedMs);
        }
        if (httpStatus == 422 && root != null) {
            String issue = firstIssue(root);
            boolean soft = "INTERNAL_SERVER_ERROR".equalsIgnoreCase(issue)
                    || "SERVICE_UNAVAILABLE".equalsIgnoreCase(issue);
            return PspCallResult.response(402,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, null, "DECLINED",
                            soft ? "SOFT" : "HARD", firstNonBlank(issue, "paypal_422")),
                    elapsedMs);
        }
        if (httpStatus == 500 && root != null
                && "INTERNAL_SERVER_ERROR".equalsIgnoreCase(textOrNull(root, "name"))) {
            return PspCallResult.response(402,
                    new PspAuthorizeResponse(psp.name(), pspAttemptKey, null, "DECLINED", "SOFT", "paypal_internal_error"),
                    elapsedMs);
        }
        return PspCallResult.response(httpStatus, null, elapsedMs);
    }

    private String getAccessToken() {
        if (cachedToken != null && Instant.now().isBefore(tokenExpiresAt)) {
            return cachedToken;
        }
        synchronized (tokenLock) {
            if (cachedToken != null && Instant.now().isBefore(tokenExpiresAt)) {
                return cachedToken;
            }
            String basic = Base64.getEncoder().encodeToString(
                    (props.clientId() + ":" + props.clientSecret()).getBytes(StandardCharsets.UTF_8));
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("grant_type", "client_credentials");

            JsonNode root = authorizeClient.post()
                    .uri("/v1/oauth2/token")
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        JsonNode body = readJson(response);
                        if (status < 200 || status >= 300 || body == null || textOrNull(body, "access_token") == null) {
                            throw new IllegalStateException("PayPal OAuth token request failed with HTTP " + status);
                        }
                        return body;
                    });

            String token = textOrNull(root, "access_token");
            long expiresIn = root.path("expires_in").asLong(3000);
            this.cachedToken = token;
            this.tokenExpiresAt = Instant.now().plusSeconds(Math.max(60, expiresIn - 120));
            return token;
        }
    }

    private record CardInput(String number, String holderName) {
    }

    static CardInput resolveTestCard(String cardToken, String cardBin) {
        String cardNumber = (cardBin != null && cardBin.startsWith("5"))
                ? "2223000048400011"
                : "4012888888881881";
        if (cardToken == null || cardToken.isBlank()) {
            return new CardInput(cardNumber, "Test Buyer");
        }
        String t = cardToken.trim();
        if (t.startsWith("CCREJECT-")) {
            return new CardInput(cardNumber, t);
        }
        return switch (t.toLowerCase(Locale.ROOT)) {
            case "tok_insufficient", "insufficient_funds" -> new CardInput(cardNumber, "CCREJECT-IF");
            case "tok_decline", "tok_hard_decline", "card_declined" -> new CardInput(cardNumber, "CCREJECT-REFUSED");
            case "tok_expired" -> new CardInput(cardNumber, "CCREJECT-EC");
            case "tok_soft_decline", "tok_failover_a", "processing_error" -> new CardInput(cardNumber, "CCREJECT-BANK_ERROR");
            default -> new CardInput(cardNumber, "Test Buyer");
        };
    }

    private static String resolveMockError(String cardToken) {
        if (cardToken == null || cardToken.isBlank()) {
            return null;
        }
        return switch (cardToken.trim().toLowerCase(Locale.ROOT)) {
            case "tok_insufficient", "insufficient_funds", "ccreject-if" -> "INSTRUMENT_DECLINED";
            case "tok_decline", "tok_hard_decline", "card_declined", "ccreject-refused" -> "TRANSACTION_REFUSED";
            case "tok_expired", "ccreject-ec" -> "REFERENCED_CARD_EXPIRED";
            case "tok_soft_decline", "tok_failover_a", "tok_failover_ab", "processing_error", "ccreject-bank_error" -> "INTERNAL_SERVER_ERROR";
            default -> null;
        };
    }

    private String resolveCurrency(String requestedCurrency) {
        if (requestedCurrency == null || requestedCurrency.isBlank() || "INR".equalsIgnoreCase(requestedCurrency)) {
            return props.fallbackCurrency().toUpperCase(Locale.ROOT);
        }
        return requestedCurrency.trim().toUpperCase(Locale.ROOT);
    }

    private static String formatAmount(long amountMinor) {
        long safe = Math.max(100, amountMinor);
        return String.format(Locale.US, "%.2f", safe / 100.0);
    }

    private static boolean isSoftProcessorCode(String code) {
        return code != null && SOFT_PROCESSOR_CODES.contains(code.trim());
    }

    private static JsonNode firstCapture(JsonNode root) {
        if (root == null) return null;
        JsonNode units = root.path("purchase_units");
        if (!units.isArray() || units.isEmpty()) return null;
        JsonNode captures = units.get(0).path("payments").path("captures");
        if (!captures.isArray() || captures.isEmpty()) return null;
        return captures.get(0);
    }

    private static String firstIssue(JsonNode root) {
        JsonNode details = root.path("details");
        if (details.isArray() && !details.isEmpty()) {
            String issue = textOrNull(details.get(0), "issue");
            if (issue != null) return issue;
        }
        return textOrNull(root, "name");
    }

    private JsonNode readJson(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            byte[] bytes = response.getBody().readAllBytes();
            return bytes.length == 0 ? null : json.readTree(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        JsonNode child = node.get(field);
        return (child == null || child.isNull()) ? null : child.asString();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
