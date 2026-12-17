package com.paymesh.psp;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Outbound PSP calls. Nothing in this class may run inside a database transaction: callers invoke it
 * strictly between TX-1 and TX-2.
 */
@Component
public class PspClient {

    public record AuthorizePayload(long amountMinor, String currency, String cardBin, String cardToken) {
    }

    private final RestClient authorizeClient;
    private final RestClient inquiryClient;

    public PspClient(RestClient.Builder builder, PspProperties props) {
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

    private static JdkClientHttpRequestFactory factory(HttpClient httpClient, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    public PspCallResult authorize(PspId psp, String pspAttemptKey, AuthorizePayload payload) {
        long start = System.nanoTime();
        try {
            return authorizeClient.post()
                    .uri("/psp/{pspId}/authorize", psp.name())
                    .header("Idempotency-Key", pspAttemptKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        PspAuthorizeResponse body = readBody(response);
                        return PspCallResult.response(status, body, elapsedMs(start));
                    });
        } catch (RuntimeException e) {
            return PspCallResult.failure(e, elapsedMs(start));
        }
    }

    /** Outcome of an idempotent compensating refund call. */
    public record RefundResult(boolean completed, int httpStatus, String refundId, String error) {
    }

    private record RefundPayload(String pspAttemptKey, long amountMinor) {
    }

    private record RefundBody(String refundId, String status, String error) {
    }

    /**
     * {@code POST /psp/{pspId}/refunds} with a caller-chosen {@code Idempotency-Key}: replays return the
     * original refund, so this is safe to retry after a crash or timeout.
     */
    public RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
        try {
            return authorizeClient.post()
                    .uri("/psp/{pspId}/refunds", psp.name())
                    .header("Idempotency-Key", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new RefundPayload(pspAttemptKey, amountMinor))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        RefundBody body;
                        try {
                            body = response.bodyTo(RefundBody.class);
                        } catch (RuntimeException e) {
                            body = null;
                        }
                        boolean ok = status == 200 && body != null && "COMPLETED".equals(body.status());
                        return new RefundResult(ok, status, body == null ? null : body.refundId(),
                                body == null ? null : body.error());
                    });
        } catch (RuntimeException e) {
            return new RefundResult(false, -1, null, e.getClass().getSimpleName());
        }
    }

    public StatusInquiryResult inquire(PspId psp, String pspAttemptKey) {
        try {
            return inquiryClient.get()
                    .uri("/psp/{pspId}/payments/{key}", psp.name(), pspAttemptKey)
                    .exchange((request, response) -> StatusInquiryResult.fromResponse(
                            response.getStatusCode().value(), readBody(response)));
        } catch (RuntimeException e) {
            return StatusInquiryResult.unknown();
        }
    }

    private static PspAuthorizeResponse readBody(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            return response.bodyTo(PspAuthorizeResponse.class);
        } catch (RuntimeException e) {
            return null; // non-JSON or unexpected error body; classification falls back to the status code
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
