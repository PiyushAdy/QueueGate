package com.queuegate.waitingroom;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QueueReconciliation {
    private static final Logger LOG = LoggerFactory.getLogger(QueueReconciliation.class);
    private static final UUID FIRST_EVENT = new UUID(0, 0);
    private static final int ENTRIES_PER_EVENT = 100;

    private final JdbcClient jdbc;
    private final RedisQueue queue;
    private final StatusStreams streams;
    private final MeterRegistry metrics;
    private final int eventsPerSweep;
    private final Map<UUID, Long> order = new HashMap<>();
    private UUID eventCursor = FIRST_EVENT;

    QueueReconciliation(JdbcClient jdbc, RedisQueue queue, StatusStreams streams, MeterRegistry metrics,
                        @Value("${queuegate.reconciliation.events-per-sweep:20}") int eventsPerSweep) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.streams = streams;
        this.metrics = metrics;
        this.eventsPerSweep = eventsPerSweep;
    }

    @Scheduled(fixedDelayString = "${queuegate.reconciliation.delay-ms:10000}")
    void sweep() {
        try {
            List<Event> events = jdbc.sql("""
                    SELECT id, status = 'CLOSED' OR booked_count >= capacity AS terminal
                    FROM events WHERE status <> 'DRAFT' AND id > :cursor
                    ORDER BY id LIMIT :limit
                    """).param("cursor", eventCursor).param("limit", eventsPerSweep)
                    .query((row, index) -> new Event(row.getObject("id", UUID.class), row.getBoolean("terminal")))
                    .list();

            for (Event event : events) {
                if (event.terminal()) {
                    queue.clear(event.id());
                    order.remove(event.id());
                } else {
                    repair(event.id());
                }
                eventCursor = event.id();
            }
            if (events.size() < eventsPerSweep) {
                eventCursor = FIRST_EVENT;
            }
        } catch (DataAccessException failure) {
            LOG.debug("Queue reconciliation will retry when dependencies recover");
        }
    }

    private void repair(UUID eventId) {
        List<RedisQueue.OrderedEntry> page = queue.entriesAfter(eventId, order.getOrDefault(eventId, 0L), ENTRIES_PER_EVENT);
        if (page.size() < ENTRIES_PER_EVENT) {
            order.remove(eventId);
        } else {
            order.put(eventId, page.getLast().order());
        }
        Map<UUID, RedisQueue.OrderedEntry> candidates = page.stream().filter(entry -> entry.entryId() != null)
                .collect(Collectors.toMap(RedisQueue.OrderedEntry::entryId, Function.identity()));
        if (candidates.isEmpty()) {
            return;
        }
        List<UUID> durable = jdbc.sql("""
                SELECT queue_entry_id FROM holds WHERE event_id = :event AND queue_entry_id IN (:entries)
                """).param("event", eventId).param("entries", candidates.keySet()).query(UUID.class).list();
        int repaired = 0;
        for (UUID entryId : durable) {
            RedisQueue.OrderedEntry entry = candidates.get(entryId);
            if (queue.acknowledgeDurable(eventId, entry.userId(), entryId)) {
                repaired++;
            }
        }
        if (repaired > 0) {
            metrics.counter("queuegate.queue.reconciled").increment(repaired);
            streams.tryInvalidate(eventId, null);
        }
    }

    private record Event(UUID id, boolean terminal) {}
}
