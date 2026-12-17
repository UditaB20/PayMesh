package com.paymesh.persistence;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * Zero-bloat transactional outbox: the event row is inserted and deleted in the caller's transaction.
 * PostgreSQL still writes the INSERT to the WAL, which is what Debezium tails (Milestone 2), while the
 * table itself stays permanently empty.
 */
@Component
public class OutboxWriter {

    public static final String PAYMENT_STATE_CHANGED = "payment.state.changed";
    public static final String PAYMENT_ATTEMPT_TELEMETRY = "payment.attempt.telemetry";
    public static final String PAYMENT_RECONCILE_REQUIRED = "payment.reconcile.required";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public OutboxWriter(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publish(String aggregateType, UUID aggregateId, String eventType, Object payload) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO outbox_events (id, aggregatetype, aggregateid, type, traceparent, payload)
                        VALUES (:id, :aggregatetype, :aggregateid, :type, :traceparent, CAST(:payload AS jsonb))
                        """)
                .param("id", id)
                .param("aggregatetype", aggregateType)
                .param("aggregateid", aggregateId.toString())
                .param("type", eventType)
                .param("traceparent", null, java.sql.Types.VARCHAR)
                .param("payload", json.writeValueAsString(payload))
                .update();
        jdbc.sql("DELETE FROM outbox_events WHERE id = :id").param("id", id).update();
        return id;
    }
}
