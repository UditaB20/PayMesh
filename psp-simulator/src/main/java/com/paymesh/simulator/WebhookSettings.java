package com.paymesh.simulator;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Outbound webhook settings of the simulator.
 *
 * @param secrets per-PSP HMAC-SHA256 shared secrets used to sign {@code X-Signature}
 * @param baseUrl default webhook target; PSP {@code X} posts to {@code <baseUrl>/X} unless its chaos
 *                profile sets {@code webhookUrl}. Empty = no webhooks by default.
 * @param maxDeliveryAttempts delivery attempts per webhook copy (retries on network errors and 5xx)
 */
@ConfigurationProperties("psp.webhooks")
public record WebhookSettings(@DefaultValue Map<String, String> secrets,
                              @DefaultValue("") String baseUrl,
                              @DefaultValue("4") int maxDeliveryAttempts) {
}
