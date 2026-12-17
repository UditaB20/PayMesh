package com.paymesh.api;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Inbound PSP webhook settings.
 *
 * @param secrets per-PSP HMAC-SHA256 shared secret, keyed by PSP id ({@code PSP_A}, ...). A PSP without a
 *                secret cannot deliver webhooks (every request is rejected with 401).
 */
@ConfigurationProperties("paymesh.webhooks")
public record WebhookProperties(@DefaultValue Map<String, String> secrets) {
}
