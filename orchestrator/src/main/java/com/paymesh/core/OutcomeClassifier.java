package com.paymesh.core;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.channels.UnresolvedAddressException;

import com.paymesh.psp.PspAuthorizeResponse;
import com.paymesh.psp.PspCallResult;

import org.springframework.stereotype.Component;

/**
 * Maps a raw PSP call result to one of four outcome buckets. The guiding rule: only call something
 * {@link OutcomeCategory#RETRYABLE_FAILURE} when the PSP provably did NOT charge. Anything that might
 * have reached the PSP and lost its answer is {@link OutcomeCategory#AMBIGUOUS_TIMEOUT}.
 */
@Component
public class OutcomeClassifier {

    public record Classification(OutcomeCategory category, String declineCode) {
    }

    public Classification classify(PspCallResult result) {
        if (result.error() != null) {
            return classifyError(result.error());
        }
        int status = result.httpStatus();
        PspAuthorizeResponse body = result.body();
        if (status >= 200 && status < 300) {
            if (body != null && "CAPTURED".equals(body.status())) {
                return new Classification(OutcomeCategory.SUCCEEDED, null);
            }
            // 2xx we can't read: the PSP might have charged.
            return new Classification(OutcomeCategory.AMBIGUOUS_TIMEOUT, "unreadable_success_response");
        }
        if (status == 402) {
            String code = body == null ? null : body.declineCode();
            if (body != null && "SOFT".equals(body.declineType())) {
                return new Classification(OutcomeCategory.RETRYABLE_FAILURE, code);
            }
            // Explicit HARD, or a decline we can't interpret: never retry a declined card elsewhere.
            return new Classification(OutcomeCategory.HARD_DECLINE, code == null ? "declined" : code);
        }
        if (status == 429 || status == 503) {
            return new Classification(OutcomeCategory.RETRYABLE_FAILURE, "http_" + status);
        }
        if (status >= 500 || status == 408) {
            // 500, 502, 504, 408...: the request may have been processed upstream.
            return new Classification(OutcomeCategory.AMBIGUOUS_TIMEOUT, "http_" + status);
        }
        // Other 4xx: the PSP rejected the request itself. Retrying elsewhere won't fix a bad request.
        return new Classification(OutcomeCategory.HARD_DECLINE, "psp_rejected_http_" + status);
    }

    private Classification classifyError(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof HttpConnectTimeoutException
                    || t instanceof ConnectException
                    || t instanceof NoRouteToHostException
                    || t instanceof UnknownHostException
                    || t instanceof UnresolvedAddressException) {
                // The request never left this host: provably not charged.
                return new Classification(OutcomeCategory.RETRYABLE_FAILURE, "connect_failed");
            }
        }
        // Read timeout, reset, broken pipe, EOF mid-response, or anything else: the PSP may have charged.
        boolean io = false;
        for (Throwable t = error; t != null; t = t.getCause()) {
            io |= t instanceof IOException;
        }
        return new Classification(OutcomeCategory.AMBIGUOUS_TIMEOUT, io ? "io_timeout_or_reset" : "client_error");
    }
}
