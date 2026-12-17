package com.paymesh.psp;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Outbound PSP settings.
 *
 * @param baseUrl              base URL of the PSP endpoints (the simulator hosts all three PSPs)
 * @param connectTimeout       TCP connect timeout; a connect failure means the request never left
 * @param readTimeout          authorize response timeout; expiry is an ambiguous outcome
 * @param statusInquiryTimeout timeout of the single bounded status inquiry after an ambiguous outcome
 */
@ConfigurationProperties("paymesh.psp")
public record PspProperties(
        @DefaultValue("http://localhost:8081") String baseUrl,
        @DefaultValue("500ms") Duration connectTimeout,
        @DefaultValue("2000ms") Duration readTimeout,
        @DefaultValue("800ms") Duration statusInquiryTimeout) {
}
