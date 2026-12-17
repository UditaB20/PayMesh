package com.paymesh.routing;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.paymesh.psp.PspId;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Milestone 1 router: a fixed priority list (default PSP_A, then PSP_B, then PSP_C). */
@Component
public class StaticPriorityRouter implements RoutingStrategy {

    private final List<PspId> priority;

    public StaticPriorityRouter(@Value("${paymesh.routing.static-priority:PSP_A,PSP_B,PSP_C}") List<PspId> priority) {
        if (priority.isEmpty()) {
            throw new IllegalArgumentException("paymesh.routing.static-priority must list at least one PSP");
        }
        this.priority = List.copyOf(priority);
    }

    @Override
    public String name() {
        return "STATIC";
    }

    @Override
    public Optional<PspId> select(RoutingContext context, Set<PspId> excluded) {
        return priority.stream().filter(psp -> !excluded.contains(psp)).findFirst();
    }
}
