package com.paymesh.psp;

import com.paymesh.psp.StatusInquiryResult.Status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class StatusInquiryResultTest {

    private static PspAuthorizeResponse body(String status, String declineType) {
        return new PspAuthorizeResponse("PSP_A", "k", "tx", status, declineType, "code");
    }

    @Test
    void capturedIsCaptured() {
        assertThat(StatusInquiryResult.fromResponse(200, body("CAPTURED", null)).status()).isEqualTo(Status.CAPTURED);
    }

    @Test
    void http404IsNotFound() {
        assertThat(StatusInquiryResult.fromResponse(404, null).status()).isEqualTo(Status.NOT_FOUND);
    }

    @Test
    void explicitNotFoundBodyIsNotFound() {
        assertThat(StatusInquiryResult.fromResponse(200, body("NOT_FOUND", null)).status()).isEqualTo(Status.NOT_FOUND);
    }

    @Test
    void explicitFailedAllowsFailover() {
        assertThat(StatusInquiryResult.fromResponse(200, body("FAILED", null)).status()).isEqualTo(Status.FAILED);
        assertThat(StatusInquiryResult.fromResponse(200, body("DECLINED", "SOFT")).status()).isEqualTo(Status.FAILED);
    }

    @Test
    void hardDeclineIsHardDeclined() {
        assertThat(StatusInquiryResult.fromResponse(200, body("DECLINED", "HARD")).status())
                .isEqualTo(Status.HARD_DECLINED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "PROCESSING", "AUTHORIZED", "SOMETHING_NEW"})
    void intermediateStatesStayUnknown(String status) {
        assertThat(StatusInquiryResult.fromResponse(200, body(status, null)).status()).isEqualTo(Status.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 504, 429, 400})
    void errorResponsesStayUnknown(int httpStatus) {
        assertThat(StatusInquiryResult.fromResponse(httpStatus, null).status()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void unreadableBodyStaysUnknown() {
        assertThat(StatusInquiryResult.fromResponse(200, null).status()).isEqualTo(Status.UNKNOWN);
    }
}
