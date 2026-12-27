package com.paymesh.psp;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("paymesh.psp.paypal")
public record PayPalProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String clientId,
        @DefaultValue("") String clientSecret,
        @DefaultValue("https://api-m.sandbox.paypal.com") String baseUrl,
        @DefaultValue("USD") String fallbackCurrency,
        @DefaultValue("2000ms") Duration connectTimeout,
        @DefaultValue("6000ms") Duration readTimeout,
        @DefaultValue("3000ms") Duration statusInquiryTimeout) {

    public boolean hasCredentials() {
        return clientId != null && !clientId.isBlank()
                && clientSecret != null && !clientSecret.isBlank();
    }
}
