package com.paymesh.messaging;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Bounded in-memory ring of recently consumed events, for diagnostics and the integration gates. */
@Component
public class ConsumedEventLog {

    private final ConcurrentLinkedDeque<ConsumedEvent> events = new ConcurrentLinkedDeque<>();
    private final AtomicInteger size = new AtomicInteger();
    private final int capacity;

    public ConsumedEventLog(@Value("${paymesh.messaging.log-capacity:50000}") int capacity) {
        this.capacity = capacity;
    }

    void add(ConsumedEvent event) {
        events.addLast(event);
        if (size.incrementAndGet() > capacity && events.pollFirst() != null) {
            size.decrementAndGet();
        }
    }

    public List<ConsumedEvent> matching(Predicate<ConsumedEvent> filter) {
        List<ConsumedEvent> out = new ArrayList<>();
        for (ConsumedEvent e : events) {
            if (filter.test(e)) {
                out.add(e);
            }
        }
        return out;
    }

    public List<ConsumedEvent> all() {
        return matching(e -> true);
    }
}
