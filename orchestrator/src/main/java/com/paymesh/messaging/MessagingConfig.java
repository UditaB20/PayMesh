package com.paymesh.messaging;

import com.paymesh.persistence.OutboxWriter;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Declares the CDC topics so they exist (with enough partitions for per-payment ordering by key) before
 * Debezium's first write and before the consumer subscribes.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "paymesh.messaging.enabled", havingValue = "true")
class MessagingConfig {

    @Bean
    NewTopic paymentStateChangedTopic(@Value("${paymesh.messaging.partitions:3}") int partitions) {
        return TopicBuilder.name("paymesh." + OutboxWriter.PAYMENT_STATE_CHANGED).partitions(partitions).build();
    }

    @Bean
    NewTopic paymentAttemptTelemetryTopic(@Value("${paymesh.messaging.partitions:3}") int partitions) {
        return TopicBuilder.name("paymesh." + OutboxWriter.PAYMENT_ATTEMPT_TELEMETRY).partitions(partitions).build();
    }

    @Bean
    NewTopic paymentReconcileRequiredTopic(@Value("${paymesh.messaging.partitions:3}") int partitions) {
        return TopicBuilder.name("paymesh." + OutboxWriter.PAYMENT_RECONCILE_REQUIRED).partitions(partitions).build();
    }
}
