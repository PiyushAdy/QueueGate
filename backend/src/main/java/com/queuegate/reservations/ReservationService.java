package com.queuegate.reservations;

import com.queuegate.core.DomainException;
import com.queuegate.core.OutboxEvents;
import com.queuegate.events.EventService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationService {
    public enum AdmissionResult { ADMITTED, ALREADY_RESOLVED, NO_CAPACITY, CLOSED, SOLD_OUT }

    public record CurrentReservation(
        String state, UUID holdId, UUID bookingId, Instant expiresAt, Instant serverTime, UUID queueEntryId,
        String eventStatus, int capacity, int bookedCount, long version
    ) {}

    public record Receipt(
        UUID id, String reference, UUID eventId, String eventName, Instant eventAt,
        String location, String artwork, Instant confirmedAt
    ) {}

    private record Inventory(String status, Instant opensAt, int holdDuration, int capacity, int held, int booked) {}
    private record Hold(UUID id, UUID eventId, UUID userId, UUID queueEntryId, String state, Instant expiresAt) {}
    private record ConfirmationKey(String requestHash, UUID bookingId) {}

    private static final String RECEIPT_SELECT = """
        SELECT b.id, b.reference, b.event_id, b.confirmed_at, e.name, e.event_at, e.location, e.artwork
        FROM bookings b JOIN events e ON e.id = b.event_id
        """;
    private static final String LOCK_HOLD = "SELECT * FROM holds WHERE id = :id FOR UPDATE";

    private final JdbcClient jdbc;
    private final OutboxEvents outbox;

    public ReservationService(JdbcClient jdbc, OutboxEvents outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Transactional
    public AdmissionResult admit(UUID eventId, UUID userId, UUID entryId) {
        Inventory inventory = lockInventory(eventId);
        boolean previouslyResolved = jdbc.sql("""
            SELECT EXISTS (SELECT 1 FROM holds WHERE queue_entry_id = :entry)
                OR EXISTS (SELECT 1 FROM bookings WHERE event_id = :event AND user_id = :user)
            """).param("entry", entryId).param("event", eventId).param("user", userId).query(Boolean.class).single();
        if (previouslyResolved) {
            return AdmissionResult.ALREADY_RESOLVED;
        }
        Instant now = databaseTime();
        if (!inventory.status().equals("OPEN") || now.isBefore(inventory.opensAt())) {
            return AdmissionResult.CLOSED;
        }
        if (inventory.booked() == inventory.capacity()) {
            return AdmissionResult.SOLD_OUT;
        }
        var activeHold = jdbc.sql("""
            SELECT expires_at FROM holds WHERE event_id = :event AND user_id = :user AND state = 'ACTIVE'
            """).param("event", eventId).param("user", userId).query(OffsetDateTime.class).optional();
        if (activeHold.isPresent()) {
            return now.isBefore(activeHold.get().toInstant())
                ? AdmissionResult.ALREADY_RESOLVED : AdmissionResult.NO_CAPACITY;
        }
        if (inventory.held() + inventory.booked() == inventory.capacity()) {
            return AdmissionResult.NO_CAPACITY;
        }
        UUID holdId = UUID.randomUUID();
        int inserted = jdbc.sql("""
            INSERT INTO holds (id, event_id, user_id, queue_entry_id, state, created_at, expires_at)
            VALUES (:hold, :event, :user, :entry, 'ACTIVE', :now, :expiresAt)
            ON CONFLICT (queue_entry_id) DO NOTHING
            """).param("hold", holdId).param("event", eventId).param("user", userId).param("entry", entryId)
            .param("now", utc(now)).param("expiresAt", utc(now.plusSeconds(inventory.holdDuration()))).update();
        if (inserted == 0) {
            return AdmissionResult.ALREADY_RESOLVED;
        }
        changeCounts(eventId, 1, 0);
        outbox.record("HOLD_CREATED", eventId, userId, holdId, null, entryId);
        return AdmissionResult.ADMITTED;
    }

    public CurrentReservation current(UUID eventId, UUID userId) {
        return jdbc.sql("""
            SELECT statement_timestamp() AS server_time, h.id AS hold_id, h.queue_entry_id, h.expires_at,
                b.id AS booking_id, e.capacity, e.booked_count, e.version,
                CASE WHEN e.status = 'OPEN' AND e.opens_at > statement_timestamp()
                     THEN 'SCHEDULED' ELSE e.status END AS event_status,
                CASE WHEN b.id IS NOT NULL THEN 'BOOKED'
                     WHEN h.state = 'ACTIVE' AND h.expires_at > statement_timestamp() THEN 'HELD'
                     WHEN h.state = 'ACTIVE' THEN 'EXPIRED'
                     ELSE COALESCE(h.state, 'NONE') END AS state
            FROM events e
            LEFT JOIN bookings b ON b.event_id = e.id AND b.user_id = :user
            LEFT JOIN LATERAL (
                SELECT id, queue_entry_id, expires_at, state FROM holds
                WHERE event_id = e.id AND user_id = :user
                ORDER BY (state = 'ACTIVE') DESC, created_at DESC, id DESC LIMIT 1
            ) h ON true
            WHERE e.id = :event AND e.status <> 'DRAFT'
            """).param("event", eventId).param("user", userId).query((row, index) -> new CurrentReservation(
                row.getString("state"), row.getObject("hold_id", UUID.class), row.getObject("booking_id", UUID.class),
                EventService.instant(row, "expires_at"), EventService.instant(row, "server_time"),
                row.getObject("queue_entry_id", UUID.class), row.getString("event_status"), row.getInt("capacity"),
                row.getInt("booked_count"), row.getLong("version")))
            .optional().orElseThrow(() -> DomainException.notFound("Event"));
    }

    @Transactional
    public Receipt confirm(UUID userId, UUID holdId, String key) {
        if (key == null || !key.matches("[!-~]{1,128}")) {
            throw new DomainException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                "Send an Idempotency-Key of 1–128 visible ASCII characters.");
        }
        UUID eventId = ownedEventForHold(userId, holdId);
        lockInventory(eventId);
        Hold hold = lockHold(holdId);
        UUID existingBooking = jdbc.sql("SELECT id FROM bookings WHERE hold_id = :id")
            .param("id", holdId).query(UUID.class).optional().orElse(null);
        UUID proposedBooking = existingBooking == null ? UUID.randomUUID() : existingBooking;
        int claimedKey = jdbc.sql("""
            INSERT INTO idempotency_keys (owner_id, operation, key, request_hash, result_reference)
            VALUES (:owner, 'confirm', :key, :hold, :booking) ON CONFLICT DO NOTHING
            """).param("owner", userId).param("key", key).param("hold", holdId.toString())
            .param("booking", proposedBooking).update();
        if (claimedKey == 0) {
            ConfirmationKey existing = jdbc.sql("""
                SELECT request_hash, result_reference FROM idempotency_keys
                WHERE owner_id = :owner AND operation = 'confirm' AND key = :key
                """).param("owner", userId).param("key", key)
                .query((row, index) -> new ConfirmationKey(row.getString("request_hash"),
                    row.getObject("result_reference", UUID.class))).single();
            if (!existing.requestHash().equals(holdId.toString())) {
                throw DomainException.conflict("IDEMPOTENCY_CONFLICT", "This key was used to confirm a different hold.");
            }
            return receipt(userId, existing.bookingId());
        }
        if (existingBooking != null) {
            return receipt(userId, existingBooking);
        }

        // Check the clock after locks and any wait for a concurrent idempotency insert.
        Instant now = databaseTime();
        if (hold.state().equals("EXPIRED") || !now.isBefore(hold.expiresAt())) {
            throw DomainException.conflict("HOLD_EXPIRED", "The hold has expired.");
        }
        if (!hold.state().equals("ACTIVE")) {
            throw DomainException.conflict("HOLD_NOT_ACTIVE", "The hold is no longer active.");
        }
        jdbc.sql("""
            INSERT INTO bookings (id, reference, event_id, user_id, hold_id, confirmed_at)
            VALUES (:id, :reference, :event, :user, :hold, :now)
            """).param("id", proposedBooking).param("reference", "QG-" + proposedBooking)
            .param("event", eventId).param("user", userId).param("hold", holdId).param("now", utc(now)).update();
        changeHoldState(holdId, "CONFIRMED");
        changeCounts(eventId, -1, 1);
        outbox.record("BOOKING_CONFIRMED", eventId, userId, holdId, proposedBooking, hold.queueEntryId());
        return receipt(userId, proposedBooking);
    }

    @Transactional
    public void cancel(UUID userId, UUID holdId) {
        UUID eventId = ownedEventForHold(userId, holdId);
        lockInventory(eventId);
        Hold hold = lockHold(holdId);
        if (hold.state().equals("CONFIRMED")) {
            throw DomainException.conflict("HOLD_ALREADY_BOOKED", "This hold has a confirmed booking.");
        }
        if (hold.state().equals("ACTIVE")) {
            if (databaseTime().isBefore(hold.expiresAt())) {
                release(hold, "CANCELLED", "HOLD_CANCELLED");
            } else {
                release(hold, "EXPIRED", "HOLD_EXPIRED");
            }
        }
    }

    List<UUID> dueHolds(int batchSize) {
        return jdbc.sql("""
            SELECT id FROM holds WHERE state = 'ACTIVE' AND expires_at <= statement_timestamp()
            ORDER BY expires_at, id LIMIT :limit
            """).param("limit", batchSize).query(UUID.class).list();
    }

    @Transactional
    public boolean expire(UUID holdId) {
        UUID eventId = jdbc.sql("SELECT event_id FROM holds WHERE id = :id")
            .param("id", holdId).query(UUID.class).single();
        lockInventory(eventId);
        Hold hold = lockHold(holdId);
        if (!hold.state().equals("ACTIVE") || databaseTime().isBefore(hold.expiresAt())) {
            return false;
        }
        release(hold, "EXPIRED", "HOLD_EXPIRED");
        return true;
    }

    public Receipt receipt(UUID userId, UUID bookingId) {
        return jdbc.sql(RECEIPT_SELECT + " WHERE b.id = :id AND (b.user_id = :user OR e.organizer_id = :user)")
            .param("id", bookingId).param("user", userId).query(ReservationService::mapReceipt).optional()
            .orElseThrow(() -> DomainException.notFound("Booking"));
    }

    public List<Receipt> bookings(UUID userId) {
        return jdbc.sql(RECEIPT_SELECT + " WHERE b.user_id = :user ORDER BY b.confirmed_at DESC, b.id")
            .param("user", userId).query(ReservationService::mapReceipt).list();
    }

    private void release(Hold hold, String state, String outboxType) {
        changeHoldState(hold.id(), state);
        changeCounts(hold.eventId(), -1, 0);
        outbox.record(outboxType, hold.eventId(), hold.userId(), hold.id(), null, hold.queueEntryId());
    }

    private UUID ownedEventForHold(UUID userId, UUID holdId) {
        return jdbc.sql("SELECT event_id FROM holds WHERE id = :id AND user_id = :user")
            .param("id", holdId).param("user", userId).query(UUID.class).optional()
            .orElseThrow(() -> DomainException.notFound("Hold"));
    }

    private Inventory lockInventory(UUID eventId) {
        return jdbc.sql("""
            SELECT status, opens_at, hold_duration_seconds, capacity, held_count, booked_count
            FROM events WHERE id = :id FOR UPDATE
            """).param("id", eventId).query((row, index) -> new Inventory(row.getString("status"),
            EventService.instant(row, "opens_at"), row.getInt("hold_duration_seconds"), row.getInt("capacity"),
            row.getInt("held_count"), row.getInt("booked_count"))).optional()
            .orElseThrow(() -> DomainException.notFound("Event"));
    }

    private Hold lockHold(UUID id) {
        return jdbc.sql(LOCK_HOLD).param("id", id).query((row, index) -> new Hold(id,
            row.getObject("event_id", UUID.class), row.getObject("user_id", UUID.class),
            row.getObject("queue_entry_id", UUID.class), row.getString("state"),
            EventService.instant(row, "expires_at"))).single();
    }

    private Instant databaseTime() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    private void changeCounts(UUID eventId, int held, int booked) {
        jdbc.sql("""
            UPDATE events SET held_count = held_count + :held, booked_count = booked_count + :booked WHERE id = :event
            """).param("held", held).param("booked", booked).param("event", eventId).update();
    }

    private void changeHoldState(UUID holdId, String state) {
        jdbc.sql("UPDATE holds SET state = :state WHERE id = :id")
            .param("state", state).param("id", holdId).update();
    }

    private static Receipt mapReceipt(ResultSet row, int index) throws SQLException {
        return new Receipt(row.getObject("id", UUID.class), row.getString("reference"),
            row.getObject("event_id", UUID.class), row.getString("name"), EventService.instant(row, "event_at"),
            row.getString("location"), row.getString("artwork"), EventService.instant(row, "confirmed_at"));
    }

    private static OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }
}
