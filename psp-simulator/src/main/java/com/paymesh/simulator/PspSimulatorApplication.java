package com.paymesh.simulator;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Programmable 3-PSP chaos simulator (PSP_A, PSP_B, PSP_C).
 *
 * <p>Uses its own config name ({@code psp-simulator.yml}) so it can also be booted in-process
 * next to the orchestrator in integration tests without picking up the orchestrator's
 * {@code application.yml}.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PspSimulatorApplication {

    public static final String CONFIG_NAME = "psp-simulator";

    public static void main(String[] args) {
        start(args);
    }

    public static ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(PspSimulatorApplication.class)
                .properties("spring.config.name=" + CONFIG_NAME)
                .run(args);
    }
}
