package com.paymesh.core;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import com.paymesh.core.OutcomeClassifier.Classification;
import com.paymesh.psp.PspAuthorizeResponse;
import com.paymesh.psp.PspCallResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;

import static org.assertj.core.api.Assertions.assertThat;

class OutcomeClassifierTest {

    private final OutcomeClassifier classifier = new OutcomeClassifier();

    private Classification http(int status, PspAuthorizeResponse body) {
        return classifier.classify(PspCallResult.response(status, body, 10));
    }

    private Classification error(Throwable t) {
        return classifier.classify(PspCallResult.failure(new ResourceAccessException("io", wrap(t)), 10));
    }

    private static IOException wrap(Throwable t) {
        return t instanceof IOException io ? io : new IOException(t);
    }

    private static PspAuthorizeResponse body(String status, String declineType, String code) {
        return new PspAuthorizeResponse("PSP_A", "k", "tx", status, declineType, code);
    }

    @Test
    void capturedIsSucceeded() {
        assertThat(http(200, body("CAPTURED", null, null)).category()).isEqualTo(OutcomeCategory.SUCCEEDED);
    }

    @Test
    void unreadable2xxIsAmbiguous() {
        assertThat(http(200, null).category()).isEqualTo(OutcomeCategory.AMBIGUOUS_TIMEOUT);
    }

    @Test
    void hardDeclineIsTerminal() {
        Classification c = http(402, body("DECLINED", "HARD", "stolen_card"));
        assertThat(c.category()).isEqualTo(OutcomeCategory.HARD_DECLINE);
        assertThat(c.declineCode()).isEqualTo("stolen_card");
    }

    @Test
    void softDeclineIsRetryable() {
        assertThat(http(402, body("DECLINED", "SOFT", "issuer_unavailable")).category())
                .isEqualTo(OutcomeCategory.RETRYABLE_FAILURE);
    }

    @Test
    void uninterpretableDeclineNeverFailsOver() {
        assertThat(http(402, null).category()).isEqualTo(OutcomeCategory.HARD_DECLINE);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void throttlingAndUnavailableAreRetryable(int status) {
        assertThat(http(status, null).category()).isEqualTo(OutcomeCategory.RETRYABLE_FAILURE);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 504, 408})
    void gatewayErrorsAreAmbiguous(int status) {
        assertThat(http(status, null).category()).isEqualTo(OutcomeCategory.AMBIGUOUS_TIMEOUT);
    }

    @Test
    void connectionRefusedIsRetryable() {
        assertThat(error(new ConnectException("refused")).category()).isEqualTo(OutcomeCategory.RETRYABLE_FAILURE);
    }

    @Test
    void connectTimeoutIsRetryable() {
        assertThat(error(new HttpConnectTimeoutException("connect timed out")).category())
                .isEqualTo(OutcomeCategory.RETRYABLE_FAILURE);
    }

    @Test
    void readTimeoutIsAmbiguous() {
        assertThat(error(new HttpTimeoutException("request timed out")).category())
                .isEqualTo(OutcomeCategory.AMBIGUOUS_TIMEOUT);
    }

    @Test
    void brokenPipeIsAmbiguous() {
        assertThat(error(new IOException("Broken pipe")).category()).isEqualTo(OutcomeCategory.AMBIGUOUS_TIMEOUT);
    }
}
