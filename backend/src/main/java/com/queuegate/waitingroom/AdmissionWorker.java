package com.queuegate.waitingroom;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.queuegate.reservations.ReservationService;
import com.queuegate.reservations.ReservationService.AdmissionResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AdmissionWorker {
    private static final Logger LOG = LoggerFactory.getLogger(AdmissionWorker.class);
    private static final UUID AFTER_START = new UUID(0, 0);

    private final JdbcClient jdbc;
    private final RedisQueue queue;
    private final ReservationService reservations;
    private final StatusStreams streams;
    private final MeterRegistry metrics;
    private final int batchSize;
    private final Duration lease;
    private final Duration interval;
    private final int eventsPerTick;
    private UUID cursor = AFTER_START;

    AdmissionWorker(JdbcClient jdbc, RedisQueue queue, ReservationService reservations, StatusStreams streams,
                    MeterRegistry metrics,
                    @Value("${queuegate.admission.batch-size:10}") int batchSize,
                    @Value("${queuegate.admission.lease-ms:5000}") long leaseMillis,
                    @Value("${queuegate.admission.interval-ms:1000}") long intervalMillis,
                    @Value("${queuegate.admission.events-per-tick:100}") int eventsPerTick) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.reservations = reservations;
        this.streams = streams;
        this.metrics = metrics;
        if (batchSize < 1 || batchSize > 100 || intervalMillis < 100 || leaseMillis <= intervalMillis || eventsPerTick < 1) {
            throw new IllegalArgumentException("Invalid queue admission worker settings");
        }
        this.batchSize = batchSize;
        this.lease = Duration.ofMillis(leaseMillis);
        this.interval = Duration.ofMillis(intervalMillis);
        this.eventsPerTick = eventsPerTick;
    }

    @Scheduled(fixedDelayString = "${queuegate.admission.scan-ms:500}")
    void scan() {
        List<Candidate> candidates;
        try {
            candidates = jdbc.sql("""
                    SELECT id, GREATEST(0, capacity - held_count - booked_count) AS available
                    FROM events
                    WHERE id > :cursor AND status = 'OPEN' AND opens_at <= clock_timestamp()
                      AND booked_count < capacity
                    ORDER BY id
                    LIMIT :limit
                    """).param("cursor", cursor).param("limit", eventsPerTick)
                    .query((row, index) -> new Candidate(row.getObject("id", UUID.class), row.getInt("available")))
                    .list();
        } catch (DataAccessException failure) {
            recordFailure("scan");
            return;
        }
        cursor = candidates.size() < eventsPerTick ? AFTER_START : candidates.getLast().id();
        for (Candidate candidate : candidates) {
            try {
                process(candidate);
            } catch (DataAccessException failure) {
                // Do not acknowledge a claim when its SQL outcome could not be
                // verified. Its Redis lease permits retry after either failure.
                recordFailure("dependency");
                return;
            }
        }
    }

    private void process(Candidate event) {
        boolean changed = false;
        for (RedisQueue.Claim claim : queue.claim(event.id(), batchSize, event.available(), lease, interval)) {
            AdmissionResult result = reservations.admit(event.id(), claim.userId(), claim.entryId());
            metrics.counter("queuegate.admission.outcomes", "result", result.name().toLowerCase(java.util.Locale.ROOT))
                    .increment();
            if (result == AdmissionResult.CLOSED || result == AdmissionResult.SOLD_OUT) {
                queue.clear(event.id());
                changed = true;
                break;
            }
            boolean dequeue = result != AdmissionResult.NO_CAPACITY;
            if (queue.resolve(event.id(), claim, dequeue) && dequeue) {
                changed = true;
            }
        }
        if (changed) {
            streams.tryInvalidate(event.id(), null);
        }
    }

    private void recordFailure(String operation) {
        metrics.counter("queuegate.admission.failures", "operation", operation).increment();
        LOG.debug("Admission worker deferring work after a dependency failure, operation={}", operation);
    }

    private record Candidate(UUID id, int available) {}
}
