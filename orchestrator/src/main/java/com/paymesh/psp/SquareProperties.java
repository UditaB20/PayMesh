package com.paymesh.psp;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("paymesh.psp.square")
public record SquareProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String accessToken,
        @DefaultValue("") String locationId,
        @DefaultValue("https://connect.squareupsandbox.com") String baseUrl,
        @DefaultValue("2026-12-16") String apiVersion,
        @DefaultValue("USD") String fallbackCurrency,
        @DefaultValue("2000ms") Duration connectTimeout,
        @DefaultValue("6000ms") Duration readTimeout,
        @DefaultValue("3000ms") Duration statusInquiryTimeout) {

    public boolean hasCredentials() {
        return accessToken != null && !accessToken.isBlank()
                && locationId != null && !locationId.isBlank();
    }
}
