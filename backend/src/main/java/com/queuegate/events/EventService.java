package com.queuegate.events;

import com.queuegate.core.DomainException;
import com.queuegate.core.OutboxEvents;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventService {
    private static final String SELECT = """
        SELECT *, CASE WHEN status = 'OPEN' AND opens_at > statement_timestamp()
                THEN 'SCHEDULED' ELSE status END AS presentation_status
        FROM events
        """;
    private static final String INPUT_COLUMNS = """
        name = :name, description = :description, location = :location, category = :category,
        artwork = :artwork, event_at = :eventAt, opens_at = :opensAt,
        hold_duration_seconds = :holdDuration, capacity = :capacity
        """;

    private final JdbcClient jdbc;
    private final OutboxEvents outbox;

    public EventService(JdbcClient jdbc, OutboxEvents outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    public List<EventView> publicEvents() {
        return jdbc.sql(SELECT + " WHERE status <> 'DRAFT' ORDER BY opens_at, id")
            .query(EventService::map).list();
    }

    public EventView publicEvent(UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id AND status <> 'DRAFT'").param("id", id)
            .query(EventService::map).optional().orElseThrow(() -> DomainException.notFound("Event"));
    }

    public List<EventView> organizerEvents(UUID ownerId) {
        return jdbc.sql(SELECT + " WHERE organizer_id = :owner ORDER BY opens_at, id").param("owner", ownerId)
            .query(EventService::map).list();
    }

    public EventView organizerEvent(UUID ownerId, UUID id) {
        return jdbc.sql(SELECT + " WHERE id = :id AND organizer_id = :owner")
            .param("id", id).param("owner", ownerId)
            .query(EventService::map).optional().orElseThrow(() -> DomainException.notFound("Event"));
    }

    @Transactional
    public EventView create(UUID ownerId, EventInput input) {
        UUID id = UUID.randomUUID();
        bind(jdbc.sql("""
            INSERT INTO events (id, organizer_id, name, description, location, category, artwork,
                event_at, opens_at, hold_duration_seconds, capacity)
            VALUES (:id, :owner, :name, :description, :location, :category, :artwork,
                :eventAt, :opensAt, :holdDuration, :capacity)
            """), input).param("id", id).param("owner", ownerId).update();
        return organizerEvent(ownerId, id);
    }

    @Transactional
    public EventView edit(UUID ownerId, UUID id, EventInput input) {
        String status = lockStatus(ownerId, id);
        if (!status.equals("DRAFT")) {
            throw DomainException.conflict("EVENT_NOT_DRAFT", "Only drafts can be edited.");
        }
        bind(jdbc.sql("UPDATE events SET " + INPUT_COLUMNS + " WHERE id = :id"), input).param("id", id).update();
        return organizerEvent(ownerId, id);
    }

    @Transactional
    public EventView publish(UUID ownerId, UUID id) {
        return transition(ownerId, id, "DRAFT", "OPEN", "EVENT_PUBLISHED");
    }

    @Transactional
    public EventView close(UUID ownerId, UUID id) {
        return transition(ownerId, id, "OPEN", "CLOSED", "EVENT_CLOSED");
    }

    private EventView transition(UUID ownerId, UUID id, String from, String to, String type) {
        String status = lockStatus(ownerId, id);
        if (status.equals(to)) {
            return organizerEvent(ownerId, id);
        }
        if (!status.equals(from)) {
            throw DomainException.conflict("EVENT_STATE_CONFLICT", "The event cannot transition from its current state.");
        }
        jdbc.sql("UPDATE events SET status = :status WHERE id = :id").param("status", to).param("id", id).update();
        outbox.record(type, id, null, null, null, null);
        return organizerEvent(ownerId, id);
    }

    private String lockStatus(UUID ownerId, UUID id) {
        return jdbc.sql("SELECT status FROM events WHERE id = :id AND organizer_id = :owner FOR UPDATE")
            .param("id", id).param("owner", ownerId).query(String.class).optional()
            .orElseThrow(() -> DomainException.notFound("Event"));
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec query, EventInput input) {
        return query.param("name", input.name().strip()).param("description", input.description())
            .param("location", input.location()).param("category", input.category()).param("artwork", input.artwork())
            .param("eventAt", input.eventAt() == null ? null : input.eventAt().atOffset(ZoneOffset.UTC))
            .param("opensAt", input.opensAt().atOffset(ZoneOffset.UTC))
            .param("holdDuration", input.holdDurationSeconds()).param("capacity", input.capacity());
    }

    private static EventView map(ResultSet row, int index) throws SQLException {
        int capacity = row.getInt("capacity");
        int held = row.getInt("held_count");
        int booked = row.getInt("booked_count");
        return new EventView(row.getObject("id", UUID.class), row.getString("name"), row.getString("description"),
            row.getString("location"), row.getString("category"), row.getString("artwork"),
            instant(row, "event_at"), instant(row, "opens_at"), row.getInt("hold_duration_seconds"),
            capacity, held, booked, capacity - held - booked, row.getString("presentation_status"), row.getLong("version"));
    }

    public static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
