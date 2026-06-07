package com.queuegate.auth;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class OrganizerBootstrap implements ApplicationRunner {
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final String email;
    private final String password;
    private final boolean seedDemo;

    OrganizerBootstrap(JdbcClient jdbc, PasswordEncoder encoder,
        @Value("${queuegate.organizer.email:}") String email,
        @Value("${queuegate.organizer.password:}") String password,
        @Value("${queuegate.seed-demo:false}") boolean seedDemo) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.email = AuthController.normalizeEmail(email);
        this.password = password;
        this.seedDemo = seedDemo;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments arguments) {
        if (email.isBlank() && password.isBlank() && !seedDemo) {
            return;
        }
        if (email.isBlank() || !email.contains("@") || email.length() > 254
                || password.isBlank() || password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException("Provide a valid organizer email and password through the environment.");
        }
        jdbc.sql("""
            INSERT INTO users (id, email, password_hash, role)
            VALUES (:id, :email, :password, 'ORGANIZER') ON CONFLICT (email) DO NOTHING
            """).param("id", UUID.randomUUID()).param("email", email).param("password", encoder.encode(password)).update();
        UUID owner = jdbc.sql("SELECT id FROM users WHERE email = :email AND role = 'ORGANIZER'")
            .param("email", email).query(UUID.class).optional()
            .orElseThrow(() -> new IllegalStateException("The bootstrap organizer email belongs to a participant."));
        if (seedDemo) {
            seed(owner, "After Hours", "An evening of electronic live sets and late-night sound.",
                "Warehouse 17", "Electronic", "afterhours", 120, 7);
            seed(owner, "Spectrum Live", "A live lineup spanning soul, house and independent dance music.",
                "The Prism Hall", "Live Music", "spectrum", 90, 12);
            seed(owner, "Sunset Sessions", "Acoustic sets and ambient selections as the sun goes down.",
                "Terrace Garden", "Indie", "sunset", 60, 19);
            seed(owner, "Future Frequency", "Experimental club music from independent artists and labels.",
                "Signal Room", "Electronic", "future", 75, 30);
        }
    }

    private void seed(UUID owner, String name, String description, String location, String category,
        String artwork, int capacity, int days) {
        UUID id = UUID.nameUUIDFromBytes((owner + ":queuegate-demo:" + artwork).getBytes(StandardCharsets.UTF_8));
        jdbc.sql("""
            INSERT INTO events (id, organizer_id, name, description, location, category, artwork, event_at, opens_at,
                hold_duration_seconds, capacity, status)
            VALUES (:id, :owner, :name, :description, :location, :category, :artwork,
                clock_timestamp() + make_interval(days => :days), clock_timestamp() - interval '1 day',
                120, :capacity, 'OPEN')
            ON CONFLICT (id) DO NOTHING
            """).param("id", id).param("owner", owner).param("name", name).param("description", description)
            .param("location", location).param("category", category).param("artwork", artwork)
            .param("days", days).param("capacity", capacity).update();
    }
}
