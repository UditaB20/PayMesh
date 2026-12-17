package com.paymesh.simulator;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

@Component
public class PspRegistry {

    public static final java.util.List<String> PSP_IDS = java.util.List.of("PSP_A", "PSP_B", "PSP_C");

    private final Map<String, SimulatedPsp> psps = new LinkedHashMap<>();

    public PspRegistry() {
        PSP_IDS.forEach(id -> psps.put(id, new SimulatedPsp(id)));
    }

    public Optional<SimulatedPsp> find(String pspId) {
        return Optional.ofNullable(psps.get(pspId));
    }

    public Iterable<SimulatedPsp> all() {
        return psps.values();
    }

    public void resetAll() {
        psps.values().forEach(SimulatedPsp::reset);
    }
}
