package com.paymesh.api;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * Verifies {@code X-Signature: <hex HMAC-SHA256 of the raw request body>} with the PSP's shared secret.
 * The comparison is constant-time ({@link MessageDigest#isEqual}) so response timing leaks nothing about
 * how many leading bytes of a forged signature were right.
 */
@Component
public class WebhookSignatureVerifier {

    static final String ALGORITHM = "HmacSHA256";

    private final Map<String, String> secrets;

    public WebhookSignatureVerifier(WebhookProperties props) {
        this.secrets = Map.copyOf(props.secrets());
    }

    public boolean verify(String pspId, byte[] rawBody, String signatureHeader) {
        String secret = secrets.get(pspId);
        if (secret == null || secret.isEmpty() || signatureHeader == null || rawBody == null) {
            return false;
        }
        byte[] presented;
        try {
            presented = HexFormat.of().parseHex(signatureHeader.trim().toLowerCase());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(sign(secret, rawBody), presented);
    }

    public static byte[] sign(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(body);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    public static String signHex(String secret, byte[] body) {
        return HexFormat.of().formatHex(sign(secret, body));
    }
}
