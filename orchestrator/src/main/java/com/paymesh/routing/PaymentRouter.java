package com.paymesh.routing;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.paymesh.psp.PspId;

import org.springframework.stereotype.Component;

/** Entry point for routing: dispatches to the strategy of a mode (the live one for new payments). */
@Component
public class PaymentRouter {

    private final RoutingStrategyHolder holder;
    private final Map<RoutingMode, RoutingStrategy> strategies = new EnumMap<>(RoutingMode.class);

    public PaymentRouter(RoutingStrategyHolder holder, List<RoutingStrategy> strategies) {
        this.holder = holder;
        strategies.forEach(s -> this.strategies.put(s.mode(), s));
        for (RoutingMode mode : RoutingMode.values()) {
            if (!this.strategies.containsKey(mode)) {
                throw new IllegalStateException("no RoutingStrategy bean for " + mode);
            }
        }
    }

    public RoutingMode currentMode() {
        return holder.current();
    }

    public Optional<Selection> select(RoutingMode mode, RoutingContext context, Set<PspId> excluded) {
        return strategies.get(mode).select(context, excluded);
    }
}
