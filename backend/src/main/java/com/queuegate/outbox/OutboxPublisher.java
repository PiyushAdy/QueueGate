package com.queuegate.outbox;

import java.util.List;
import java.util.UUID;

import com.queuegate.waitingroom.RedisQueue;
import com.queuegate.waitingroom.StatusStreams;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcClient jdbc;
    private final RedisQueue queue;
    private final StatusStreams streams;
    private final MeterRegistry metrics;
    private final int batchSize;
    private final int maxAttempts;

    OutboxPublisher(JdbcClient jdbc, RedisQueue queue, StatusStreams streams, MeterRegistry metrics,
                    @Value("${queuegate.outbox.batch-size:30}") int batchSize,
                    @Value("${queuegate.outbox.max-attempts:20}") int maxAttempts) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.streams = streams;
        this.metrics = metrics;
        if (batchSize < 1 || batchSize > 100 || maxAttempts < 1) {
            throw new IllegalArgumentException("Invalid outbox publisher settings");
        }
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${queuegate.outbox.delay-ms:400}")
    public void run() {
        UUID token = UUID.randomUUID();
        try {
            for (Delivery delivery : claim(token)) {
                // A failed Redis round-trip should not consume a separate timeout
                // for every row in a batch while the shared dependency is down.
                if (!deliver(delivery, token)) {
                    releaseRemaining(token);
                    break;
                }
            }
        } catch (DataAccessException failure) {
            metrics.counter("queuegate.outbox.publish", "result", "database_error").increment();
            LOG.debug("Outbox delivery deferred following a database failure");
        }
    }

    private List<Delivery> claim(UUID token) {
        return jdbc.sql("""
                WITH candidates AS (
                    SELECT id FROM outbox
                    WHERE published_at IS NULL AND failed_at IS NULL
                      AND retry_at <= statement_timestamp()
                      AND (leased_until IS NULL OR leased_until <= statement_timestamp())
                    ORDER BY retry_at, created_at, id
                    LIMIT :limit
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox o SET lease_token = :token, leased_until = clock_timestamp() + interval '30 seconds'
                FROM candidates c WHERE c.id = o.id
                RETURNING o.id, o.aggregate_id, o.event_type, o.attempts,
                  nullif(o.payload ->> 'userId', '')::uuid AS user_id,
                  nullif(o.payload ->> 'queueEntryId', '')::uuid AS entry_id
                """).param("limit", batchSize).param("token", token)
                .query((row, index) -> new Delivery(row.getObject("id", UUID.class),
                        row.getObject("aggregate_id", UUID.class), row.getString("event_type"),
                        row.getObject("user_id", UUID.class), row.getObject("entry_id", UUID.class), row.getInt("attempts")))
                .list();
    }

    private boolean deliver(Delivery delivery, UUID token) {
        boolean queueChanged;
        boolean broadcast = "EVENT_CLOSED".equals(delivery.type()) || "EVENT_PUBLISHED".equals(delivery.type());
        try {
            queueChanged = delivery.queueEntryId() != null && delivery.userId() != null
                    && queue.acknowledgeDurable(delivery.eventId(), delivery.userId(), delivery.queueEntryId());
            if ("EVENT_CLOSED".equals(delivery.type()) || isFinalBooking(delivery)) {
                queue.clear(delivery.eventId());
                broadcast = true;
            }
            streams.invalidate(delivery.eventId(), broadcast || queueChanged ? null : delivery.userId());
        } catch (DataAccessException failure) {
            int attempt = delivery.attempts() + 1;
            boolean terminal = attempt >= maxAttempts;
            long retryAfter = Math.min(300, 1L << Math.min(9, attempt));
            jdbc.sql("""
                    UPDATE outbox SET attempts = attempts + 1, retry_at = clock_timestamp() + :seconds * interval '1 second',
                        failed_at = CASE WHEN :terminal THEN clock_timestamp() ELSE NULL END,
                        lease_token = NULL, leased_until = NULL
                    WHERE id = :id AND lease_token = :token AND published_at IS NULL
                    """).param("seconds", retryAfter).param("terminal", terminal)
                    .param("id", delivery.id()).param("token", token).update();
            metrics.counter("queuegate.outbox.publish", "result", terminal ? "terminal" : "retry").increment();
            if (terminal) {
                LOG.atWarn().addKeyValue("outboxId", delivery.id()).addKeyValue("eventId", delivery.eventId())
                        .addKeyValue("attempts", attempt).log("Outbox delivery reached retry limit");
            }
            return false;
        }
        int updated = jdbc.sql("""
                UPDATE outbox SET attempts = attempts + 1, published_at = clock_timestamp(),
                    lease_token = NULL, leased_until = NULL
                WHERE id = :id AND lease_token = :token AND published_at IS NULL
                """).param("id", delivery.id()).param("token", token).update();
        if (updated == 1) {
            metrics.counter("queuegate.outbox.publish", "result", "published").increment();
        }
        return true;
    }

    private boolean isFinalBooking(Delivery delivery) {
        return "BOOKING_CONFIRMED".equals(delivery.type()) && jdbc.sql("""
                SELECT booked_count = capacity FROM events WHERE id = :event
                """).param("event", delivery.eventId()).query(Boolean.class).single();
    }

    private void releaseRemaining(UUID token) {
        jdbc.sql("""
                UPDATE outbox SET lease_token = NULL, leased_until = NULL
                WHERE lease_token = :token
                """).param("token", token).update();
    }

    private record Delivery(UUID id, UUID eventId, String type, UUID userId, UUID queueEntryId, int attempts) {}
}
