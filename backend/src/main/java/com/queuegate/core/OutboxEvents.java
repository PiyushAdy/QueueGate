package com.queuegate.core;

import java.sql.Types;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class OutboxEvents {
    private final JdbcClient jdbc;

    public OutboxEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // Call inside the inventory transaction while holding the event row lock.
    public void record(String type, UUID eventId, UUID userId, UUID holdId, UUID bookingId, UUID queueEntryId) {
        long version = jdbc.sql("UPDATE events SET version = version + 1 WHERE id = :id RETURNING version")
            .param("id", eventId).query(Long.class).single();
        jdbc.sql("""
            INSERT INTO outbox (id, event_type, aggregate_id, version, payload)
            VALUES (:id, :type, :eventId, :version, jsonb_build_object(
                'eventId', CAST(:eventId AS uuid), 'userId', CAST(:userId AS uuid),
                'holdId', CAST(:holdId AS uuid), 'bookingId', CAST(:bookingId AS uuid),
                'queueEntryId', CAST(:queueEntryId AS uuid)))
            """)
            .param("id", UUID.randomUUID()).param("type", type)
            .param("eventId", eventId).param("version", version)
            .param("userId", userId, Types.OTHER).param("holdId", holdId, Types.OTHER)
            .param("bookingId", bookingId, Types.OTHER).param("queueEntryId", queueEntryId, Types.OTHER)
            .update();
    }
}
