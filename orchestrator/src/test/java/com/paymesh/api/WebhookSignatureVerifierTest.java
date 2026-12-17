package com.paymesh.api;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureVerifierTest {

    private final WebhookSignatureVerifier verifier =
            new WebhookSignatureVerifier(new WebhookProperties(Map.of("PSP_A", "Jefe", "PSP_B", "other")));

    // RFC 4231, test case 2.
    private static final byte[] BODY = "what do ya want for nothing?".getBytes(StandardCharsets.US_ASCII);
    private static final String RFC_4231_TC2 = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843";

    @Test
    void acceptsTheRfc4231Vector() {
        assertThat(WebhookSignatureVerifier.signHex("Jefe", BODY)).isEqualTo(RFC_4231_TC2);
        assertThat(verifier.verify("PSP_A", BODY, RFC_4231_TC2)).isTrue();
        assertThat(verifier.verify("PSP_A", BODY, RFC_4231_TC2.toUpperCase())).isTrue();
    }

    @Test
    void rejectsEverythingElse() {
        assertThat(verifier.verify("PSP_A", BODY, null)).isFalse();
        assertThat(verifier.verify("PSP_A", BODY, "")).isFalse();
        assertThat(verifier.verify("PSP_A", BODY, "zz")).isFalse();
        assertThat(verifier.verify("PSP_A", BODY, RFC_4231_TC2.substring(2))).isFalse();
        assertThat(verifier.verify("PSP_B", BODY, RFC_4231_TC2)).as("another PSP's secret").isFalse();
        assertThat(verifier.verify("PSP_C", BODY, RFC_4231_TC2)).as("PSP without a secret").isFalse();
        assertThat(verifier.verify("PSP_A", "what do ya want for nothing!".getBytes(StandardCharsets.US_ASCII),
                RFC_4231_TC2)).as("tampered body").isFalse();
    }
}
