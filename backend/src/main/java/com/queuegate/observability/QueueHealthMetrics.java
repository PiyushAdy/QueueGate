package com.queuegate.observability;

import java.util.concurrent.atomic.AtomicReference;

import com.queuegate.waitingroom.RedisQueue;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class QueueHealthMetrics {
    private static final Logger LOG = LoggerFactory.getLogger(QueueHealthMetrics.class);

    private final JdbcClient jdbc;
    private final RedisQueue queue;
    private final AtomicReference<Inventory> inventory = new AtomicReference<>(Inventory.unavailable());
    private final AtomicReference<QueueState> waiting = new AtomicReference<>(QueueState.unavailable());

    QueueHealthMetrics(JdbcClient jdbc, RedisQueue queue, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.queue = queue;
        Gauge.builder("queuegate.queue.waiting", waiting, value -> value.get().waiting()).register(registry);
        Gauge.builder("queuegate.queue.claimed", waiting, value -> value.get().claimed()).register(registry);
        Gauge.builder("queuegate.inventory.mismatches", inventory, value -> value.get().mismatches()).register(registry);
        Gauge.builder("queuegate.hold.expiry.delay.seconds", inventory, value -> value.get().expiryDelay()).register(registry);
        Gauge.builder("queuegate.outbox.pending", inventory, value -> value.get().pending()).register(registry);
        Gauge.builder("queuegate.outbox.oldest.seconds", inventory, value -> value.get().oldest()).register(registry);
        Gauge.builder("queuegate.outbox.terminal", inventory, value -> value.get().failed()).register(registry);
    }

    @Scheduled(fixedDelayString = "${queuegate.metrics.sample-ms:5000}")
    void sample() {
        try {
            Inventory latest = jdbc.sql("""
                    WITH expiry AS (
                        SELECT COALESCE(EXTRACT(EPOCH FROM statement_timestamp() - min(expires_at)), 0) AS delay
                        FROM holds WHERE state = 'ACTIVE' AND expires_at <= statement_timestamp()
                    ), delivery AS (
                        SELECT count(*) FILTER (WHERE failed_at IS NULL) AS pending,
                               count(*) FILTER (WHERE failed_at IS NOT NULL) AS failed,
                               COALESCE(EXTRACT(EPOCH FROM statement_timestamp() - min(created_at)
                                 FILTER (WHERE failed_at IS NULL)), 0) AS oldest
                        FROM outbox WHERE published_at IS NULL
                    )
                    SELECT expiry.delay, delivery.pending, delivery.failed, delivery.oldest
                    FROM expiry CROSS JOIN delivery
                    """).query((row, index) -> new Inventory(inventory.get().mismatches(), row.getDouble("delay"),
                            row.getLong("pending"), row.getDouble("oldest"), row.getLong("failed"))).single();
            inventory.updateAndGet(previous -> latest.withMismatches(previous.mismatches()));
        } catch (DataAccessException failure) {
            inventory.set(Inventory.unavailable());
        }
        try {
            var counts = queue.totalCounts();
            waiting.set(new QueueState(counts.waiting(), counts.claimed()));
        } catch (DataAccessException failure) {
            waiting.set(QueueState.unavailable());
        }
    }

    @Scheduled(fixedDelayString = "${queuegate.metrics.reconcile-ms:30000}")
    void checkInventory() {
        try {
            long mismatches = jdbc.sql("""
                    WITH held AS (
                        SELECT event_id, count(*) AS total FROM holds WHERE state = 'ACTIVE' GROUP BY event_id
                    ), booked AS (
                        SELECT event_id, count(*) AS total FROM bookings GROUP BY event_id
                    )
                    SELECT count(*) FROM events e
                    LEFT JOIN held ON held.event_id = e.id
                    LEFT JOIN booked ON booked.event_id = e.id
                    WHERE e.held_count <> COALESCE(held.total, 0)
                       OR e.booked_count <> COALESCE(booked.total, 0)
                    """).query(Long.class).single();
            double previous = inventory.getAndUpdate(value -> value.withMismatches(mismatches)).mismatches();
            if (mismatches > 0 && previous != mismatches) {
                LOG.atError().addKeyValue("mismatchedEvents", mismatches).log("Inventory reconciliation found a mismatch");
            }
        } catch (DataAccessException failure) {
            inventory.getAndUpdate(value -> value.withMismatches(Double.NaN));
        }
    }

    private record QueueState(double waiting, double claimed) {
        private static QueueState unavailable() {
            return new QueueState(Double.NaN, Double.NaN);
        }
    }

    private record Inventory(double mismatches, double expiryDelay, double pending, double oldest, double failed) {
        private static Inventory unavailable() {
            return new Inventory(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }

        private Inventory withMismatches(double latest) {
            return new Inventory(latest, expiryDelay, pending, oldest, failed);
        }
    }
}
