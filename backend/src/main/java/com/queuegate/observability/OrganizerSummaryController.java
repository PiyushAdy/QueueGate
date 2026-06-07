package com.queuegate.observability;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.queuegate.auth.Identity;
import com.queuegate.core.DomainException;
import com.queuegate.events.EventService;
import com.queuegate.events.EventView;
import com.queuegate.waitingroom.RedisQueue;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

@RestController
@RequestMapping("/api/organizer/events")
class OrganizerSummaryController {
    private final EventService events;
    private final JdbcClient jdbc;
    private final RedisQueue queue;

    OrganizerSummaryController(EventService events, JdbcClient jdbc, RedisQueue queue) {
        this.events = events;
        this.jdbc = jdbc;
        this.queue = queue;
    }

    @GetMapping("/{eventId}/summary")
    ResponseEntity<Summary> summary(@AuthenticationPrincipal Identity identity, @PathVariable UUID eventId) {
        if (identity == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue.");
        }
        if (!"ORGANIZER".equals(identity.role())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "ORGANIZER_REQUIRED", "Organizer access is required.");
        }
        EventView event = events.organizerEvent(identity.id(), eventId);
        Long waitingCount = null;
        boolean queueAvailable = true;
        try {
            RedisQueue.QueueCounts counts = queue.counts(event.id());
            waitingCount = "OPEN".equals(event.status()) && event.bookedCount() < event.capacity()
                    ? counts.waiting() : 0L;
        } catch (DataAccessException unavailable) {
            queueAvailable = false;
        }
        List<Activity> activity = jdbc.sql("""
                SELECT event_type, created_at FROM outbox
                WHERE aggregate_id = :event AND version <= :version
                ORDER BY version DESC LIMIT 8
                """).param("event", eventId).param("version", event.version()).query((row, index) ->
                new Activity(row.getString("event_type"), row.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Summary(event, waitingCount, queueAvailable, Instant.now(), activity));
    }

    record Summary(EventView event, Long waitingCount, boolean queueAvailable, Instant updatedAt,
                   List<Activity> recentActivity) {}
    record Activity(String type, Instant occurredAt) {}
}
