package com.paymesh.psp;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("paymesh.psp.braintree")
public record BraintreeProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String merchantId,
        @DefaultValue("") String publicKey,
        @DefaultValue("") String privateKey,
        @DefaultValue("https://payments.sandbox.braintree-api.com") String baseUrl,
        @DefaultValue("2026-12-01") String apiVersion,
        @DefaultValue("2000ms") Duration connectTimeout,
        @DefaultValue("6000ms") Duration readTimeout,
        @DefaultValue("3000ms") Duration statusInquiryTimeout) {

    public boolean hasCredentials() {
        return publicKey != null && !publicKey.isBlank()
                && privateKey != null && !privateKey.isBlank();
    }
}
