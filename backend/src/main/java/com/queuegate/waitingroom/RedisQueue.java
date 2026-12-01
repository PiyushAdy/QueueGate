package com.queuegate.waitingroom;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisQueue {
    private static final RedisScript<Long> JOIN = script("join", Long.class);
    private static final RedisScript<List> STATUS = script("status", List.class);
    private static final RedisScript<List> CLAIM = script("claim", List.class);
    private static final RedisScript<Long> RESOLVE = script("resolve", Long.class);
    private static final RedisScript<Long> LEAVE = script("leave", Long.class);
    private static final RedisScript<Long> LIMIT = script("limit", Long.class);
    private static final RedisScript<List> SCAN_ENTRIES = script("scan-entries", List.class);

    private final StringRedisTemplate redis;

    public RedisQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void join(UUID eventId, UUID userId, UUID terminalEntry) {
        redis.execute(JOIN, keys(eventId), userId.toString(), UUID.randomUUID().toString(),
                terminalEntry == null ? "" : terminalEntry.toString());
    }

    Optional<Entry> status(UUID eventId, UUID userId) {
        List<?> result = redis.execute(STATUS, keys(eventId), userId.toString());
        if (result == null || result.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Entry(UUID.fromString((String) result.get(0)),
                Long.parseLong((String) result.get(1))));
    }

    List<Claim> claim(UUID eventId, int batch, int available, Duration lease, Duration interval) {
        UUID token = UUID.randomUUID();
        List<?> result = redis.execute(CLAIM, keys(eventId), Integer.toString(batch),
                Integer.toString(available), Long.toString(lease.toMillis()), Long.toString(interval.toMillis()),
                token.toString());
        if (result == null || result.isEmpty()) {
            return List.of();
        }
        List<Claim> claims = new ArrayList<>(result.size() / 2);
        for (int i = 0; i < result.size(); i += 2) {
            claims.add(new Claim(UUID.fromString((String) result.get(i)),
                    UUID.fromString((String) result.get(i + 1)), token));
        }
        return claims;
    }

    boolean resolve(UUID eventId, Claim claim, boolean remove) {
        return resolve(eventId, claim.userId(), claim.entryId(), claim.token().toString(), remove);
    }

    /**
     * A committed SQL outcome is stronger than a Redis claim. An old notification can
     * only remove the exact entry it resolved, so it cannot affect a later rejoin.
     */
    public boolean acknowledgeDurable(UUID eventId, UUID userId, UUID entryId) {
        return resolve(eventId, userId, entryId, "", true);
    }

    private boolean resolve(UUID eventId, UUID userId, UUID entryId, String token, boolean remove) {
        Long changed = redis.execute(RESOLVE, keys(eventId), userId.toString(), entryId.toString(),
                token, remove ? "remove" : "release");
        return Long.valueOf(1).equals(changed);
    }

    long leave(UUID eventId, UUID userId) {
        Long result = redis.execute(LEAVE, keys(eventId), userId.toString());
        return result == null ? 0 : result;
    }

    public void clear(UUID eventId) {
        redis.delete(keys(eventId));
    }

    public QueueCounts counts(UUID eventId) {
        List<String> keys = keys(eventId);
        Long waiting = redis.opsForZSet().zCard(keys.get(0));
        Long claimed = redis.opsForZSet().zCard(keys.get(2));
        return new QueueCounts(waiting == null ? 0 : waiting, claimed == null ? 0 : claimed);
    }

    public QueueCounts totalCounts() {
        long waiting = 0;
        long claimed = 0;
        Set<String> visited = new HashSet<>();
        ScanOptions options = ScanOptions.scanOptions().match("queuegate:event:*:waiting").count(200).build();
        try (var cursor = redis.scan(options)) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                if (visited.add(key)) {
                    Long size = redis.opsForZSet().zCard(key);
                    Long inFlight = redis.opsForZSet().zCard(key.substring(0, key.length() - "waiting".length()) + "claimed");
                    waiting += size == null ? 0 : size;
                    claimed += inFlight == null ? 0 : inFlight;
                }
            }
        }
        return new QueueCounts(waiting, claimed);
    }

    List<OrderedEntry> entriesAfter(UUID eventId, long after, int limit) {
        List<?> result = redis.execute(SCAN_ENTRIES, keys(eventId), Long.toString(after), Integer.toString(limit));
        if (result == null || result.isEmpty()) {
            return List.of();
        }
        List<OrderedEntry> entries = new ArrayList<>(result.size() / 3);
        for (int i = 0; i < result.size(); i += 3) {
            String entry = (String) result.get(i + 2);
            entries.add(new OrderedEntry(UUID.fromString((String) result.get(i)),
                    entry.isEmpty() ? null : UUID.fromString(entry), (long) Double.parseDouble((String) result.get(i + 1))));
        }
        return entries;
    }

    long rateLimit(UUID userId, String operation, int requestsPerMinute) {
        String key = "queuegate:limit:" + operation + ":" + userId;
        Long milliseconds = redis.execute(LIMIT, List.of(key), "60000", Integer.toString(requestsPerMinute));
        return milliseconds == null ? 0 : Math.max(0, milliseconds);
    }

    private List<String> keys(UUID eventId) {
        String prefix = "queuegate:event:{" + eventId + "}:";
        return List.of(prefix + "waiting", prefix + "entries", prefix + "claimed", prefix + "tokens",
                prefix + "sequence", prefix + "cadence");
    }

    private static <T> RedisScript<T> script(String name, Class<T> result) {
        return RedisScript.of(new ClassPathResource("redis/" + name + ".lua"), result);
    }

    record Entry(UUID id, long position) {}
    record OrderedEntry(UUID userId, UUID entryId, long order) {}
    record Claim(UUID userId, UUID entryId, UUID token) {}
    public record QueueCounts(long waiting, long claimed) {}
}
