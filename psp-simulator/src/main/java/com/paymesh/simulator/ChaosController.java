package com.paymesh.simulator;

import java.util.ArrayList;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Live fault injection, without restarting the simulator. */
@RestController
@RequestMapping("/chaos")
public class ChaosController {

    private final PspRegistry registry;

    public ChaosController(PspRegistry registry) {
        this.registry = registry;
    }

    @PutMapping("/{pspId}")
    public ResponseEntity<ChaosProfile> put(@PathVariable String pspId, @RequestBody ChaosProfile profile) {
        return registry.find(pspId)
                .map(psp -> {
                    psp.profile(profile);
                    return ResponseEntity.ok(psp.profile());
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{pspId}")
    public ResponseEntity<ChaosProfile> get(@PathVariable String pspId) {
        return registry.find(pspId).map(psp -> ResponseEntity.ok(psp.profile()))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{pspId}/stats")
    public ResponseEntity<SimulatedPsp.Stats> stats(@PathVariable String pspId) {
        return registry.find(pspId).map(psp -> ResponseEntity.ok(psp.stats()))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/stats")
    public List<SimulatedPsp.Stats> allStats() {
        List<SimulatedPsp.Stats> out = new ArrayList<>();
        registry.all().forEach(psp -> out.add(psp.stats()));
        return out;
    }

    /** Restores every PSP to a healthy profile and forgets all charges (test isolation). */
    @DeleteMapping
    public ResponseEntity<Void> resetAll() {
        registry.resetAll();
        return ResponseEntity.noContent().build();
    }
}
