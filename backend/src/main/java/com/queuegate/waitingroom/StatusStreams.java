package com.queuegate.waitingroom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class StatusStreams {
    private static final Logger LOG = LoggerFactory.getLogger(StatusStreams.class);
    private static final ChannelTopic TOPIC = new ChannelTopic("queuegate:status");
    private static final int CONNECTIONS_PER_USER = 4;

    private final RedisConnectionFactory connections;
    private final StringRedisTemplate redis;
    private final int maxConnections;
    private final Map<UUID, List<Stream>> byEvent = new HashMap<>();
    private final Map<UUID, Integer> connectionsByUser = new HashMap<>();
    private RedisMessageListenerContainer listener;
    private boolean stopping;
    private int active;

    StatusStreams(RedisConnectionFactory connections, StringRedisTemplate redis, MeterRegistry metrics,
                  @Value("${queuegate.sse.max-connections:800}") int maxConnections) {
        this.connections = connections;
        this.redis = redis;
        this.maxConnections = maxConnections;
        Gauge.builder("queuegate.sse.active", this, StatusStreams::active).register(metrics);
    }

    SseEmitter connect(UUID eventId, UUID userId) {
        Stream stream;
        synchronized (this) {
            if (stopping) {
                throw WaitingRoomService.queueUnavailable();
            }
            if (active >= maxConnections || connectionsByUser.getOrDefault(userId, 0) >= CONNECTIONS_PER_USER) {
                throw new QueueRateLimitException(10);
            }
            SseEmitter emitter = new SseEmitter(Duration.ofMinutes(5).toMillis());
            stream = new Stream(eventId, userId, emitter);
            byEvent.computeIfAbsent(eventId, ignored -> new ArrayList<>()).add(stream);
            connectionsByUser.merge(userId, 1, Integer::sum);
            active++;
        }
        stream.emitter().onCompletion(() -> remove(stream));
        stream.emitter().onTimeout(() -> {
            remove(stream);
            stream.emitter().complete();
        });
        stream.emitter().onError(error -> remove(stream));
        send(stream, "status");
        return stream.emitter();
    }

    public void invalidate(UUID eventId, UUID userId) {
        String notification = userId == null ? eventId.toString() : eventId + "/" + userId;
        redis.convertAndSend(TOPIC.getTopic(), notification);
    }

    void tryInvalidate(UUID eventId, UUID userId) {
        try {
            invalidate(eventId, userId);
        } catch (DataAccessException failure) {
            LOG.debug("Queue status hint unavailable for event {}", eventId);
        }
    }

    @Scheduled(fixedDelayString = "${queuegate.sse.listener-retry-ms:5000}")
    void startSubscriber() {
        synchronized (this) {
            if (stopping || listener != null) {
                return;
            }
        }
        // Keep Redis subscription startup outside the application lifecycle. A
        // cold Redis outage must not prevent serving PostgreSQL receipts.
        RedisMessageListenerContainer candidate = new RedisMessageListenerContainer();
        candidate.setConnectionFactory(connections);
        candidate.setMaxSubscriptionRegistrationWaitingTime(1_500);
        candidate.addMessageListener((message, pattern) ->
                onNotification(new String(message.getBody(), StandardCharsets.UTF_8)), TOPIC);
        try {
            candidate.afterPropertiesSet();
            candidate.start();
            synchronized (this) {
                if (!stopping) {
                    listener = candidate;
                    return;
                }
            }
            closeListener(candidate);
        } catch (RuntimeException failure) {
            closeListener(candidate);
            LOG.debug("Waiting to connect the queue status subscriber", failure);
        }
    }

    private void onNotification(String value) {
        String[] parts = value.split("/", 2);
        UUID eventId;
        UUID userId;
        try {
            eventId = UUID.fromString(parts[0]);
            userId = parts.length == 2 ? UUID.fromString(parts[1]) : null;
        } catch (IllegalArgumentException failure) {
            return;
        }
        List<Stream> streams;
        synchronized (this) {
            streams = List.copyOf(byEvent.getOrDefault(eventId, List.of()));
        }
        for (Stream stream : streams) {
            if (userId == null || userId.equals(stream.userId())) {
                send(stream, "status");
            }
        }
    }

    @Scheduled(fixedDelayString = "${queuegate.sse.heartbeat-ms:15000}")
    void heartbeat() {
        List<Stream> streams;
        synchronized (this) {
            streams = byEvent.values().stream().flatMap(List::stream).toList();
        }
        streams.forEach(stream -> send(stream, "heartbeat"));
    }

    private void send(Stream stream, String type) {
        try {
            stream.emitter().send(SseEmitter.event().name(type).data("{}"));
        } catch (IOException | IllegalStateException failure) {
            remove(stream);
            stream.emitter().complete();
        }
    }

    private synchronized int active() {
        return active;
    }

    private synchronized void remove(Stream stream) {
        List<Stream> eventStreams = byEvent.get(stream.eventId());
        if (eventStreams == null || !eventStreams.remove(stream)) {
            return;
        }
        if (eventStreams.isEmpty()) {
            byEvent.remove(stream.eventId());
        }
        connectionsByUser.computeIfPresent(stream.userId(), (user, count) -> count == 1 ? null : count - 1);
        active--;
    }

    @PreDestroy
    @EventListener(ContextClosedEvent.class)
    void shutdown() {
        RedisMessageListenerContainer subscriber;
        List<Stream> remaining;
        synchronized (this) {
            if (stopping) {
                return;
            }
            stopping = true;
            subscriber = listener;
            remaining = byEvent.values().stream().flatMap(List::stream).toList();
        }
        remaining.forEach(stream -> stream.emitter().complete());
        if (subscriber != null) {
            closeListener(subscriber);
        }
    }

    private void closeListener(RedisMessageListenerContainer container) {
        try {
            container.destroy();
        } catch (Exception failure) {
            LOG.debug("Could not close the queue status subscriber", failure);
        }
    }

    private record Stream(UUID eventId, UUID userId, SseEmitter emitter) {}
}
