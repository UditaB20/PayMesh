package com.paymesh.psp;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Default adapter talking to PayMesh's local {@code psp-simulator} service.
 */
@Component
public class SimulatorPspAdapter implements PspAdapter {

    private final RestClient authorizeClient;
    private final RestClient inquiryClient;

    public SimulatorPspAdapter(RestClient.Builder builder, PspProperties props) {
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
        return "simulator";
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

    private record RefundPayload(String pspAttemptKey, long amountMinor) {
    }

    private record RefundBody(String refundId, String status, String error) {
    }

    @Override
    public PspClient.RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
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
                        return new PspClient.RefundResult(ok, status, body == null ? null : body.refundId(),
                                body == null ? null : body.error());
                    });
        } catch (RuntimeException e) {
            return new PspClient.RefundResult(false, -1, null, e.getClass().getSimpleName());
        }
    }

    @Override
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
            return null;
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
