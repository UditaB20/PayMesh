package com.paymesh.routing.bandit;

import java.time.Clock;
import java.util.random.RandomGenerator;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class BanditConfig {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Thread-safe random source for sampling and exploration; tests may replace it with a seeded one. */
    @Bean
    @ConditionalOnMissingBean(name = "routingRandom")
    RandomGenerator routingRandom() {
        return new ThreadSafeRandom();
    }

    /** Delegates to a per-thread generator, so concurrent checkouts never contend on one seed. */
    static final class ThreadSafeRandom implements RandomGenerator {
        @Override
        public long nextLong() {
            return java.util.concurrent.ThreadLocalRandom.current().nextLong();
        }

        @Override
        public double nextDouble() {
            return java.util.concurrent.ThreadLocalRandom.current().nextDouble();
        }

        @Override
        public double nextGaussian() {
            return java.util.concurrent.ThreadLocalRandom.current().nextGaussian();
        }
    }
}
