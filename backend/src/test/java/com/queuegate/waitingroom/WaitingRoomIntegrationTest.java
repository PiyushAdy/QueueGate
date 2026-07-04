package com.queuegate.waitingroom;

import static com.queuegate.reservations.ReservationService.AdmissionResult.ADMITTED;
import static com.queuegate.reservations.ReservationService.AdmissionResult.ALREADY_RESOLVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.queuegate.QueueGateApplication;
import com.queuegate.core.DomainException;
import com.queuegate.events.EventInput;
import com.queuegate.events.EventService;
import com.queuegate.outbox.OutboxPublisher;
import com.queuegate.reservations.ReservationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0", "queuegate.admission.scan-ms=3600000",
        "queuegate.outbox.delay-ms=3600000", "queuegate.reconciliation.delay-ms=3600000",
        "queuegate.expiry.enabled=false", "spring.data.redis.timeout=600ms", "queuegate.rate.join-per-minute=5"
})
@Testcontainers
class WaitingRoomIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.14-alpine")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.9-alpine").withExposedPorts(6379)
            .withCommand("sh", "-ec", "while true; do redis-server --save '' --appendonly no; sleep 1; done");

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired ReservationService reservations;
    @Autowired RedisQueue queue;
    @Autowired WaitingRoomService waitingRoom;
    @Autowired QueueReconciliation reconciliation;
    @Autowired StatusStreams streams;
    @Autowired OutboxPublisher publisher;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;
    @LocalManagementPort int managementPort;

    @Test
    void preservesOrderAndReclaimsAWorkerThatCommittedBeforeRedisAcknowledgement() {
        UUID event = event(1);
        UUID first = user("PARTICIPANT");
        UUID second = user("PARTICIPANT");
        assertThat(waitingRoom.join(event, first).position()).isEqualTo(1);
        assertThat(waitingRoom.join(event, first).position()).isEqualTo(1);
        assertThat(waitingRoom.join(event, second).position()).isEqualTo(2);

        var claim = queue.claim(event, 1, 1, Duration.ofMillis(250), Duration.ofMillis(30)).getFirst();
        assertThat(claim.userId()).isEqualTo(first);
        assertThatThrownBy(() -> waitingRoom.leave(event, first)).isInstanceOfSatisfying(DomainException.class,
                failure -> assertThat(failure.code()).isEqualTo("ADMISSION_IN_PROGRESS"));
        assertThat(reservations.admit(event, first, claim.entryId())).isEqualTo(ADMITTED);
        var reclaimed = await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(40)).until(
                () -> queue.claim(event, 1, 0, Duration.ofSeconds(2), Duration.ofMillis(30)), list -> !list.isEmpty())
                .getFirst();
        assertThat(reclaimed.entryId()).isEqualTo(claim.entryId());
        assertThat(reclaimed.token()).isNotEqualTo(claim.token());
        assertThat(reservations.admit(event, first, reclaimed.entryId())).isEqualTo(ALREADY_RESOLVED);
        assertThat(queue.resolve(event, claim, true)).isFalse();
        assertThat(queue.resolve(event, reclaimed, true)).isTrue();
        assertThat(waitingRoom.snapshot(event, first).state()).isEqualTo("ADMITTED");
        assertThat(waitingRoom.snapshot(event, second).position()).isEqualTo(1);
        assertThat(held(event)).isEqualTo(1);
    }

    @Test
    void repairsAStaleQueueProjectionFromCommittedHoldsAndRejectsItsOldReplay() {
        UUID event = event(2);
        UUID participant = user("PARTICIPANT");
        waitingRoom.join(event, participant);
        UUID entry = queue.status(event, participant).orElseThrow().id();
        assertThat(reservations.admit(event, participant, entry)).isEqualTo(ADMITTED);
        assertThat(queue.status(event, participant)).isPresent();
        reconciliation.sweep();
        assertThat(queue.status(event, participant)).isEmpty();

        UUID hold = reservations.current(event, participant).holdId();
        jdbc.sql("UPDATE holds SET expires_at = clock_timestamp() - interval '1 second' WHERE id = :hold")
                .param("hold", hold).update();
        assertThat(waitingRoom.join(event, participant).state()).isEqualTo("WAITING");
        UUID rejoined = queue.status(event, participant).orElseThrow().id();
        assertThat(rejoined).isNotEqualTo(entry);
        assertThat(queue.acknowledgeDurable(event, participant, entry)).isFalse();
        assertThat(queue.status(event, participant).orElseThrow().id()).isEqualTo(rejoined);
    }

    @Test
    void redisOutagePreservesDurableAccessAndAQueueResetAllowsSafeRejoin() throws Exception {
        UUID event = event(2);
        UUID booked = user("PARTICIPANT");
        UUID admitted = user("PARTICIPANT");
        UUID waiting = user("PARTICIPANT");
        reservations.admit(event, booked, UUID.randomUUID());
        var booking = reservations.confirm(booked, reservations.current(event, booked).holdId(), "before-reset");
        reservations.admit(event, admitted, UUID.randomUUID());
        waitingRoom.join(event, waiting);

        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertThat(waitingRoom.snapshot(event, booked).bookingId()).isEqualTo(booking.id());
            assertThat(waitingRoom.snapshot(event, admitted).state()).isEqualTo("ADMITTED");
            assertThat(waitingRoom.snapshot(event, waiting).state()).isEqualTo("UNAVAILABLE");
            assertThatThrownBy(() -> waitingRoom.join(event, waiting)).isInstanceOfSatisfying(DomainException.class,
                    failure -> assertThat(failure.status().value()).isEqualTo(503));
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }

        String beforeRestart = REDIS.execInContainer("redis-cli", "INFO", "server").getStdout().lines()
                .filter(line -> line.startsWith("run_id:")).findFirst().orElseThrow();
        REDIS.execInContainer("redis-cli", "SHUTDOWN", "NOSAVE");
        await().ignoreExceptions().atMost(Duration.ofSeconds(8)).until(() -> REDIS.execInContainer(
                "redis-cli", "INFO", "server").getStdout().lines()
                .anyMatch(line -> line.startsWith("run_id:") && !line.equals(beforeRestart)));
        await().atMost(Duration.ofSeconds(8)).until(() -> waitingRoom.snapshot(event, waiting).queueAvailable());
        assertThat(waitingRoom.snapshot(event, waiting).state()).isEqualTo("NONE");
        assertThat(waitingRoom.join(event, waiting).state()).isEqualTo("WAITING");
        assertThat(waitingRoom.snapshot(event, booked).bookingId()).isEqualTo(booking.id());
        assertThat(held(event)).isEqualTo(1);
    }

    @Test
    void retriesAnOutboxDeliveryAfterItsLeaseAndIgnoresAnOlderReplay() {
        UUID event = event(2);
        UUID participant = user("PARTICIPANT");
        waitingRoom.join(event, participant);
        UUID entry = queue.status(event, participant).orElseThrow().id();
        assertThat(reservations.admit(event, participant, entry)).isEqualTo(ADMITTED);
        UUID delivery = jdbc.sql("SELECT id FROM outbox WHERE aggregate_id = :event AND event_type = 'HOLD_CREATED'")
                .param("event", event).query(UUID.class).single();

        // The previous worker sent its hint and applied its queue cleanup,
        // then exited before recording publication in PostgreSQL.
        queue.acknowledgeDurable(event, participant, entry);
        streams.invalidate(event, participant);
        jdbc.sql("""
                UPDATE outbox SET lease_token = :token, leased_until = clock_timestamp() + interval '30 seconds'
                WHERE id = :id
                """).param("token", UUID.randomUUID()).param("id", delivery).update();
        publisher.run();
        assertThat(published(delivery)).isFalse();

        reservations.cancel(participant, reservations.current(event, participant).holdId());
        waitingRoom.join(event, participant);
        UUID newEntry = queue.status(event, participant).orElseThrow().id();
        jdbc.sql("UPDATE outbox SET leased_until = clock_timestamp() - interval '1 second' WHERE id = :id")
                .param("id", delivery).update();
        publisher.run();
        assertThat(published(delivery)).isTrue();
        assertThat(queue.status(event, participant).orElseThrow().id()).isEqualTo(newEntry);
        assertThat(held(event)).isZero();
    }

    @Test
    void postgresqlOutageDoesNotAcknowledgeAnUncommittedClaim() {
        UUID event = event(1);
        UUID participant = user("PARTICIPANT");
        waitingRoom.join(event, participant);
        var claim = queue.claim(event, 1, 1, Duration.ofSeconds(3), Duration.ofMillis(50)).getFirst();
        String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "connectTimeout=1";
        var client = new org.postgresql.ds.PGSimpleDataSource();
        client.setUrl(url);
        client.setUser(POSTGRES.getUsername());
        client.setPassword(POSTGRES.getPassword());
        client.setSocketTimeout(1);
        var isolatedJdbc = JdbcClient.create(client);
        var isolatedReservations = new ReservationService(isolatedJdbc, new com.queuegate.core.OutboxEvents(isolatedJdbc));
        POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();
        try {
            assertThatThrownBy(() -> isolatedReservations.admit(event, participant, claim.entryId()))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(queue.status(event, participant).orElseThrow().id()).isEqualTo(claim.entryId());
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        }
        assertThat(held(event)).isZero();
        assertThat(reservations.admit(event, participant, claim.entryId())).isEqualTo(ADMITTED);
        assertThat(held(event)).isEqualTo(1);
    }

    @Test
    void sharedSessionSseAndConfirmationSurviveChangingApiReplica() throws Exception {
        UUID event = event(1);
        jdbc.sql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements").update();
        long sessionQueries = jdbcSessionQueries();
        var properties = Map.<String, Object>ofEntries(
                Map.entry("server.port", "0"), Map.entry("management.server.port", "0"),
                Map.entry("spring.datasource.url", POSTGRES.getJdbcUrl()),
                Map.entry("spring.datasource.username", POSTGRES.getUsername()),
                Map.entry("spring.datasource.password", POSTGRES.getPassword()),
                Map.entry("spring.data.redis.host", REDIS.getHost()),
                Map.entry("spring.data.redis.port", REDIS.getMappedPort(6379)),
                Map.entry("queuegate.admission.scan-ms", 3600000), Map.entry("queuegate.outbox.delay-ms", 3600000),
                Map.entry("queuegate.reconciliation.delay-ms", 3600000), Map.entry("queuegate.expiry.enabled", false));
        String[] args = properties.entrySet().stream().map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new);
        try (var replica = new SpringApplicationBuilder(QueueGateApplication.class).run(args);
             var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            int secondPort = replica.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
            var initialCsrf = getJson(client, port, "/api/auth/csrf");
            String registration = json.writeValueAsString(Map.of(
                    "email", UUID.randomUUID() + "@example.test", "password", "integration-password"));
            var registrationResponse = client.send(write(port, "/api/auth/register", initialCsrf)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(registration)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(registrationResponse.statusCode()).isEqualTo(200);
            UUID participant = UUID.fromString(getJson(client, secondPort, "/api/auth/me").get("id").asString());
            String statusPath = "/api/events/" + event + "/me";
            assertThat(getJson(client, secondPort, statusPath).get("state").asString()).isEqualTo("NONE");
            var crossReplicaCsrf = getJson(client, port, "/api/auth/csrf");
            var joined = client.send(write(secondPort, "/api/events/" + event + "/queue", crossReplicaCsrf)
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(joined.statusCode()).isEqualTo(200);
            assertThat(getJson(client, port, statusPath).get("state").asString()).isEqualTo("WAITING");
            assertThat(jdbcSessionQueries() - sessionQueries).isZero();
            await().atMost(Duration.ofSeconds(5)).until(() -> REDIS.execInContainer(
                    "redis-cli", "--raw", "PUBSUB", "NUMSUB", "queuegate:status").getStdout().trim().endsWith("\n2"));
            var request = read(secondPort, statusPath + "/events").header("Accept", "text/event-stream").GET().build();
            var sse = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(sse.statusCode()).isEqualTo(200);
            try (var lines = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8))) {
                assertThat(executor.submit(() -> nextStatus(lines)).get(3, TimeUnit.SECONDS)).isEqualTo("event:status");
                UUID entry = queue.status(event, participant).orElseThrow().id();
                assertThat(reservations.admit(event, participant, entry)).isEqualTo(ADMITTED);
                streams.invalidate(event, participant);
                assertThat(executor.submit(() -> nextStatus(lines)).get(3, TimeUnit.SECONDS)).isEqualTo("event:status");
                UUID hold = UUID.fromString(getJson(client, secondPort, statusPath).get("holdId").asString());

                JsonNode csrf = getJson(client, secondPort, "/api/auth/csrf");
                String confirmPath = "/api/holds/" + hold + "/confirm";
                var first = client.sendAsync(write(port, confirmPath, csrf).header("Idempotency-Key", "replica-retry")
                        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                var second = client.sendAsync(write(secondPort, confirmPath, csrf).header("Idempotency-Key", "replica-retry")
                        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                var committed = first.get(4, TimeUnit.SECONDS);
                var replay = second.get(4, TimeUnit.SECONDS);
                assertThat(committed.statusCode()).isBetween(200, 201);
                assertThat(replay.statusCode()).isBetween(200, 201);
                String bookingId = json.readTree(committed.body()).get("id").asString();
                assertThat(json.readTree(replay.body()).get("id").asString()).isEqualTo(bookingId);
                assertThat(getJson(client, secondPort, statusPath).get("bookingId").asString()).isEqualTo(bookingId);
                assertThat(jdbc.sql("SELECT count(*) FROM bookings WHERE event_id = :event")
                        .param("event", event).query(Long.class).single()).isEqualTo(1);
            }
        }
    }

    @Test
    void prometheusIsScrapeableOnTheManagementPortOnly() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(read(managementPort, "/actuator/health/readiness").GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            assertThat(client.send(read(managementPort, "/actuator/prometheus").GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            assertThat(client.send(read(port, "/actuator/prometheus").GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isIn(401, 403);
        }
    }

    private long jdbcSessionQueries() {
        return jdbc.sql("""
                SELECT COALESCE(sum(calls), 0)::bigint FROM pg_stat_statements
                WHERE query ~* '[([:space:]]spring_session(_attributes)?([)[:space:]]|$)'
                  AND query ~* '^(select|insert|update|delete)'
                """).query(Long.class).single();
    }

    private String nextStatus(BufferedReader lines) throws java.io.IOException {
        String line;
        while ((line = lines.readLine()) != null) {
            if (line.equals("event:status")) {
                return line;
            }
        }
        return null;
    }

    private JsonNode getJson(HttpClient client, int target, String path) throws Exception {
        var response = client.send(read(target, path).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + " " + response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpRequest.Builder write(int target, String path, JsonNode csrf) {
        return read(target, path).header(csrf.get("headerName").asString(), csrf.get("token").asString());
    }

    private HttpRequest.Builder read(int target, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + target + path)).timeout(Duration.ofSeconds(8));
    }

    private long held(UUID event) {
        return jdbc.sql("SELECT count(*) FROM holds WHERE event_id = :event AND state = 'ACTIVE'")
                .param("event", event).query(Long.class).single();
    }

    private boolean published(UUID delivery) {
        return jdbc.sql("SELECT published_at IS NOT NULL FROM outbox WHERE id = :id")
                .param("id", delivery).query(Boolean.class).single();
    }

    private UUID event(int capacity) {
        UUID organizer = user("ORGANIZER");
        var input = new EventInput("Test reservation", null, null, null, null, null,
                Instant.now().minusSeconds(60), 90, capacity);
        return events.publish(organizer, events.create(organizer, input).id()).id();
    }

    private UUID user(String role) {
        UUID user = UUID.randomUUID();
        jdbc.sql("INSERT INTO users (id, email, password_hash, role) VALUES (:id, :email, 'test', :role)")
                .param("id", user).param("email", user + "@example.test").param("role", role).update();
        return user;
    }
}
