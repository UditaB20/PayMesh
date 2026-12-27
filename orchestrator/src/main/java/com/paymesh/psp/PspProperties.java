package com.paymesh.psp;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("paymesh.psp")
public record PspProperties(
        @DefaultValue("http://localhost:8081") String baseUrl,
        @DefaultValue("500ms") Duration connectTimeout,
        @DefaultValue("2000ms") Duration readTimeout,
        @DefaultValue("800ms") Duration statusInquiryTimeout,
        @DefaultValue Map<String, String> providers) {

    public String providerFor(PspId psp) {
        if (providers == null || providers.isEmpty()) {
            return "simulator";
        }
        String expectedKey = normalize(psp.name());
        String raw = providers.entrySet().stream()
                .filter(entry -> normalize(entry.getKey()).equals(expectedKey))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
        if (raw == null || raw.isBlank()) {
            return "simulator";
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalize(String key) {
        return key.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
    }
}
