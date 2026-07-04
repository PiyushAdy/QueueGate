package com.queuegate.reservations;

import static com.queuegate.reservations.ReservationService.AdmissionResult.ADMITTED;
import static com.queuegate.reservations.ReservationService.AdmissionResult.ALREADY_RESOLVED;
import static com.queuegate.reservations.ReservationService.AdmissionResult.CLOSED;
import static com.queuegate.reservations.ReservationService.AdmissionResult.NO_CAPACITY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.queuegate.auth.AuthController;
import com.queuegate.auth.SecurityConfiguration;
import com.queuegate.core.ApiErrors;
import com.queuegate.core.DomainException;
import com.queuegate.core.OutboxEvents;
import com.queuegate.events.EventInput;
import com.queuegate.events.EventService;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(classes = ReservationCoreTest.ConfigurationUnderTest.class,
    properties = {
        "management.server.port=0",
        "spring.jdbc.template.query-timeout=20s"
    }, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ReservationCoreTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({ReservationService.class, ReservationController.class, EventService.class, OutboxEvents.class,
        AuthController.class, SecurityConfiguration.class, ApiErrors.class})
    static class ConfigurationUnderTest {}

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.14-alpine");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.9-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired ReservationService reservations;
    @Autowired EventService events;
    @Autowired TransactionTemplate transaction;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    @Test
    void participantSessionEnforcesCsrfAndServerSideRole() throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        try (var client = HttpClient.newBuilder().cookieHandler(cookies).build()) {
            String email = UUID.randomUUID() + "@example.test";
            String registration = json.writeValueAsString(java.util.Map.of(
                "email", email, "password", "test-password", "role", "ORGANIZER"));
            var withoutToken = call(client, request("/api/auth/register").POST(HttpRequest.BodyPublishers.ofString(registration)));
            assertThat(withoutToken.statusCode()).isEqualTo(403);

            var initial = call(client, request("/api/auth/csrf").GET());
            assertThat(initial.statusCode()).isEqualTo(200);
            String anonymousSession = sessionKey(cookies);
            assertThat(redis.hasKey(anonymousSession)).isTrue();
            var token = json.readTree(initial.body());
            var signedUp = call(client, request("/api/auth/register")
                .header(token.get("headerName").asString(), token.get("token").asString())
                .POST(HttpRequest.BodyPublishers.ofString(registration)));
            assertThat(signedUp.statusCode()).isEqualTo(200);
            String authenticatedSession = sessionKey(cookies);
            assertThat(authenticatedSession).isNotEqualTo(anonymousSession);
            assertThat(redis.hasKey(anonymousSession)).isFalse();
            assertThat(redis.getExpire(authenticatedSession, TimeUnit.SECONDS)).isBetween(28_790L, 28_800L);
            assertThat(signedUp.headers().firstValue("Set-Cookie").orElseThrow())
                .contains("QUEUEGATE_SESSION=", "HttpOnly", "SameSite=Lax");
            assertThat(json.readTree(signedUp.body()).get("role").asString()).isEqualTo("PARTICIPANT");
            assertThat(call(client, request("/api/auth/me").GET()).body()).isEqualTo(signedUp.body());
            assertThat(call(client, request("/api/organizer/events").GET()).statusCode()).isEqualTo(403);

            var refreshed = json.readTree(call(client, request("/api/auth/csrf").GET()).body());
            var logout = call(client, request("/api/auth/logout")
                .header(refreshed.get("headerName").asString(), refreshed.get("token").asString())
                .POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(logout.statusCode()).isEqualTo(204);
            assertThat(redis.hasKey(authenticatedSession)).isFalse();
            assertThat(call(client, request("/api/auth/me").GET()).statusCode()).isEqualTo(401);
        }
    }

    private String sessionKey(CookieManager cookies) {
        String value = cookies.getCookieStore().getCookies().stream()
            .filter(cookie -> cookie.getName().equals("QUEUEGATE_SESSION")).findFirst().orElseThrow().getValue();
        return "queuegate:session:sessions:" + new String(Base64.getDecoder().decode(value),
            java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void concurrentAdmissionAndConfirmationKeepFiveDurableBookings() throws Exception {
        UUID owner = user("ORGANIZER");
        UUID event = event(owner, 5);
        List<UUID> participants = new ArrayList<>();
        for (int index = 0; index < 25; index++) {
            participants.add(user("PARTICIPANT"));
        }
        var admissions = concurrently(25, index ->
            reservations.admit(event, participants.get(index), UUID.randomUUID()));
        assertThat(admissions.stream().filter(ADMITTED::equals)).hasSize(5);
        assertThat(admissions.stream().filter(NO_CAPACITY::equals)).hasSize(20);
        var holds = jdbc.sql("SELECT id, user_id FROM holds WHERE event_id = :event")
            .param("event", event).query((row, index) -> new OwnedHold(
                row.getObject("id", UUID.class), row.getObject("user_id", UUID.class))).list();

        var confirmations = concurrently(25, index -> {
            OwnedHold hold = holds.get(index % holds.size());
            return reservations.confirm(hold.user(), hold.id(), "confirm-" + (index % 10)).id();
        });

        assertThat(confirmations).hasSize(25);
        for (int index = 0; index < 5; index++) {
            UUID committed = confirmations.get(index);
            for (int retry = index + 5; retry < 25; retry += 5) {
                assertThat(confirmations.get(retry)).isEqualTo(committed);
            }
        }
        assertThat(confirmations.stream().distinct()).hasSize(5);
        var snapshot = events.organizerEvent(owner, event);
        assertThat(snapshot.heldCount()).isZero();
        assertThat(snapshot.bookedCount()).isEqualTo(5);
        assertThat(snapshot.available()).isZero();
        assertThat(count("SELECT count(*) FROM bookings WHERE event_id = :event", event)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM outbox WHERE aggregate_id = :event AND event_type = 'BOOKING_CONFIRMED'", event))
            .isEqualTo(5);
    }

    @Test
    void terminalQueueEntryCannotAllocateAgainAndClosePreservesValidHold() {
        UUID owner = user("ORGANIZER");
        UUID event = event(owner, 1);
        UUID participant = user("PARTICIPANT");
        UUID firstEntry = UUID.randomUUID();
        assertThat(reservations.admit(event, participant, firstEntry)).isEqualTo(ADMITTED);
        UUID firstHold = reservations.current(event, participant).holdId();
        reservations.cancel(participant, firstHold);
        reservations.cancel(participant, firstHold);
        assertThat(reservations.admit(event, participant, firstEntry)).isEqualTo(ALREADY_RESOLVED);

        assertThat(reservations.admit(event, participant, UUID.randomUUID())).isEqualTo(ADMITTED);
        UUID secondHold = reservations.current(event, participant).holdId();
        events.close(owner, event);
        assertThat(reservations.admit(event, user("PARTICIPANT"), UUID.randomUUID())).isEqualTo(CLOSED);
        var receipt = reservations.confirm(participant, secondHold, "closed-valid");
        assertThat(reservations.confirm(participant, secondHold, "closed-valid")).isEqualTo(receipt);
        assertThat(reservations.confirm(participant, secondHold, "different-key")).isEqualTo(receipt);
        assertThatThrownBy(() -> reservations.confirm(participant, firstHold, "closed-valid"))
            .isInstanceOfSatisfying(DomainException.class, error ->
                assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
        assertThatThrownBy(() -> reservations.receipt(user("PARTICIPANT"), receipt.id()))
            .isInstanceOfSatisfying(DomainException.class, error -> assertThat(error.status().value()).isEqualTo(404));
        assertThat(reservations.current(event, participant).state()).isEqualTo("BOOKED");
        assertThat(events.organizerEvent(owner, event).bookedCount()).isEqualTo(1);
    }

    @Test
    void confirmationRechecksDatabaseClockAfterWaitingForInventoryLock() throws Exception {
        UUID owner = user("ORGANIZER");
        UUID event = event(owner, 1);
        UUID participant = user("PARTICIPANT");
        reservations.admit(event, participant, UUID.randomUUID());
        UUID hold = reservations.current(event, participant).holdId();
        jdbc.sql("UPDATE holds SET expires_at = clock_timestamp() + interval '8 seconds' WHERE id = :id")
            .param("id", hold).update();
        var started = new CountDownLatch(1);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> confirmation = transaction.execute(status -> {
                jdbc.sql("SELECT id FROM events WHERE id = :id FOR UPDATE").param("id", event).query(UUID.class).single();
                Future<String> pending = threads.submit(() -> {
                    started.countDown();
                    try {
                        reservations.confirm(participant, hold, "deadline-race");
                        return "CONFIRMED";
                    } catch (DomainException error) {
                        return error.code();
                    }
                });
                await(started);
                long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (true) {
                    // Refresh activity data within the open transaction.
                    jdbc.sql("SELECT pg_stat_clear_snapshot()")
                        .query().listOfRows();

                    boolean waiting = jdbc.sql("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity
                            WHERE wait_event_type = 'Lock'
                              AND query LIKE '%FROM events WHERE id = %FOR UPDATE%'
                              AND pg_backend_pid() = ANY(pg_blocking_pids(pid))
                        )
                        """).query(Boolean.class).single();

                    if (waiting) {
                        break;
                    }
                    if (System.nanoTime() > timeout) {
                        throw new AssertionError("Confirmation did not wait on inventory lock");
                    }
                    awaitBriefly();
                }
                assertThat(jdbc.sql("""
                    SELECT expires_at > clock_timestamp()
                    FROM holds WHERE id = :id
                    """).param("id", hold).query(Boolean.class).single())
                    .as("Confirmation must be blocked before the hold expires")
                    .isTrue();

                jdbc.sql("""
                    SELECT pg_sleep(GREATEST(0, EXTRACT(EPOCH FROM expires_at - clock_timestamp())) + 0.05)
                    FROM holds WHERE id = :id
                    """).param("id", hold).query().listOfRows();
                return pending;
            });
            assertThat(confirmation.get(5, TimeUnit.SECONDS)).isEqualTo("HOLD_EXPIRED");
        }

        assertThat(events.organizerEvent(owner, event).heldCount()).isEqualTo(1);
        UUID freshEntry = UUID.randomUUID();
        assertThat(reservations.current(event, participant).state()).isEqualTo("EXPIRED");
        assertThat(reservations.admit(event, participant, freshEntry)).isEqualTo(NO_CAPACITY);
        assertThat(reservations.expire(hold)).isTrue();
        assertThat(reservations.expire(hold)).isFalse();
        assertThat(events.organizerEvent(owner, event).heldCount()).isZero();
        assertThat(count("SELECT count(*) FROM bookings WHERE event_id = :event", event)).isZero();
        assertThat(reservations.admit(event, participant, freshEntry)).isEqualTo(ADMITTED);
    }

    @Test
    void rollbackRemovesInventoryAndOutboxChangesTogether() {
        UUID owner = user("ORGANIZER");
        UUID event = event(owner, 1);
        UUID participant = user("PARTICIPANT");
        UUID entry = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            assertThat(reservations.admit(event, participant, entry)).isEqualTo(ADMITTED);
            status.setRollbackOnly();
        });
        assertThat(reservations.current(event, participant).state()).isEqualTo("NONE");
        assertThat(events.organizerEvent(owner, event).heldCount()).isZero();
        assertThat(count("SELECT count(*) FROM outbox WHERE aggregate_id = :event AND event_type = 'HOLD_CREATED'", event))
            .isZero();
        assertThat(reservations.admit(event, participant, entry)).isEqualTo(ADMITTED);
    }

    @Test
    void concurrentCancellationAndConfirmationHaveOneDurableWinner() throws Exception {
        UUID owner = user("ORGANIZER");
        UUID event = event(owner, 1);
        UUID participant = user("PARTICIPANT");
        reservations.admit(event, participant, UUID.randomUUID());
        UUID hold = reservations.current(event, participant).holdId();

        List<String> outcomes = concurrently(2, caller -> {
            try {
                if (caller == 0) {
                    reservations.confirm(participant, hold, "cancellation-race");
                    return "BOOKED";
                }
                reservations.cancel(participant, hold);
                return "CANCELLED";
            } catch (DomainException error) {
                return error.code();
            }
        });
        String state = reservations.current(event, participant).state();
        long bookings = count("SELECT count(*) FROM bookings WHERE event_id = :event", event);
        if (state.equals("BOOKED")) {
            assertThat(outcomes).containsExactly("BOOKED", "HOLD_ALREADY_BOOKED");
            assertThat(bookings).isEqualTo(1);
        } else {
            assertThat(state).isEqualTo("CANCELLED");
            assertThat(outcomes).containsExactly("HOLD_NOT_ACTIVE", "CANCELLED");
            assertThat(bookings).isZero();
        }
        var inventory = events.organizerEvent(owner, event);
        assertThat(inventory.heldCount()).isZero();
        assertThat(inventory.bookedCount()).isEqualTo(Math.toIntExact(bookings));
        assertThat(count("""
                SELECT count(*) FROM outbox WHERE aggregate_id = :event
                AND event_type IN ('BOOKING_CONFIRMED', 'HOLD_CANCELLED')
                """, event)).isEqualTo(1);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json");
    }

    private static HttpResponse<String> call(HttpClient client, HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private UUID event(UUID owner, int capacity) {
        UUID event = events.create(owner,
            new EventInput("Integration Event", null, null, null, null, null, Instant.now().minusSeconds(60), 120, capacity))
            .id();
        events.publish(owner, event);
        return event;
    }

    private UUID user(String role) {
        UUID user = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, email, password_hash, role) VALUES (:id, :email, 'test', :role)")
            .param("id", user).param("email", user + "@example.test").param("role", role).update();
        return user;
    }

    private long count(String sql, UUID event) {
        return jdbc.sql(sql).param("event", event).query(Long.class).single();
    }

    private static <T> List<T> concurrently(int size, IntFunction<T> task) throws Exception {
        var barrier = new CyclicBarrier(size);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>(size);
            for (int index = 0; index < size; index++) {
                int operand = index;
                futures.add(threads.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return task.apply(operand);
                }));
            }
            List<T> results = new ArrayList<>(size);
            for (Future<T> future : futures) {
                results.add(future.get(15, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Confirmation thread did not start");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void awaitBriefly() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private record OwnedHold(UUID id, UUID user) {}
}
