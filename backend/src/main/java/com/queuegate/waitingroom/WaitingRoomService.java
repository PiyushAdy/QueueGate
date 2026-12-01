package com.queuegate.waitingroom;

import java.util.Optional;
import java.util.UUID;

import com.queuegate.core.DomainException;
import com.queuegate.reservations.ReservationService;
import com.queuegate.reservations.ReservationService.CurrentReservation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
class WaitingRoomService {
    private final ReservationService reservations;
    private final RedisQueue queue;
    private final StatusStreams streams;
    private final int joinLimit;
    private final int statusLimit;

    WaitingRoomService(ReservationService reservations, RedisQueue queue, StatusStreams streams,
                       @Value("${queuegate.rate.join-per-minute:20}") int joinLimit,
                       @Value("${queuegate.rate.status-per-minute:240}") int statusLimit) {
        this.reservations = reservations;
        this.queue = queue;
        this.streams = streams;
        this.joinLimit = joinLimit;
        this.statusLimit = statusLimit;
    }

    ReservationSnapshot snapshot(UUID eventId, UUID userId) {
        return read(eventId, userId, availableAndWithinLimit(userId, "status", statusLimit), null);
    }

    ReservationSnapshot join(UUID eventId, UUID userId) {
        boolean redisAvailable = availableAndWithinLimit(userId, "join", joinLimit);
        CurrentReservation current = reservations.current(eventId, userId);
        if (durable(current)) {
            return view(stateName(current), current, redisAvailable, null);
        }
        if (!"OPEN".equals(current.eventStatus())) {
            throw switch (current.eventStatus()) {
                case "CLOSED" -> new DomainException(HttpStatus.CONFLICT, "EVENT_CLOSED", "Reservations have closed.");
                default -> new DomainException(HttpStatus.CONFLICT, "EVENT_NOT_OPEN", "Reservations have not opened.");
            };
        }
        if (soldOut(current)) {
            throw new DomainException(HttpStatus.CONFLICT, "SOLD_OUT", "All tickets have been booked.");
        }
        if (!redisAvailable) {
            throw queueUnavailable();
        }
        try {
            queue.join(eventId, userId, terminal(current) ? current.queueEntryId() : null);
        } catch (DataAccessException failure) {
            throw queueUnavailable();
        }
        return read(eventId, userId, true, null);
    }

    ReservationSnapshot leave(UUID eventId, UUID userId) {
        CurrentReservation current = reservations.current(eventId, userId);
        if (durable(current)) {
            return view(stateName(current), current, true, null);
        }
        if (!"OPEN".equals(current.eventStatus()) || soldOut(current)) {
            return settled(current, false, null);
        }
        try {
            long removed = queue.leave(eventId, userId);
            if (removed < 0) {
                // Once claimed, the worker must resolve the entry. Re-read so an
                // already committed hold can immediately be shown and cancelled.
                ReservationSnapshot afterClaim = read(eventId, userId, true, null);
                if ("WAITING".equals(afterClaim.state())) {
                    throw new DomainException(HttpStatus.CONFLICT, "ADMISSION_IN_PROGRESS",
                            "Your entry is being processed. Check your reservation again before leaving.");
                }
                return afterClaim;
            }
            if (removed > 0) {
                streams.tryInvalidate(eventId, null);
            }
            return read(eventId, userId, true, "LEFT");
        } catch (DataAccessException failure) {
            throw queueUnavailable();
        }
    }

    private ReservationSnapshot read(UUID eventId, UUID userId, boolean redisAvailable, String fallback) {
        CurrentReservation current = reservations.current(eventId, userId);
        if (redisAvailable && !durable(current) && !soldOut(current) && "OPEN".equals(current.eventStatus())) {
            try {
                Optional<RedisQueue.Entry> queueEntry = queue.status(eventId, userId);
                if (queueEntry.isPresent()
                        && (!terminal(current) || !queueEntry.get().id().equals(current.queueEntryId()))) {
                    return view("WAITING", current, true, queueEntry.get().position());
                }
                if (queueEntry.isEmpty()) {
                    // A worker may have committed and acknowledged after our first
                    // SQL read. An absent Redis entry is not proof of lost state.
                    current = reservations.current(eventId, userId);
                }
            } catch (DataAccessException failure) {
                redisAvailable = false;
            }
        }
        return settled(current, redisAvailable, fallback);
    }

    private ReservationSnapshot settled(CurrentReservation current, boolean redisAvailable, String fallback) {
        String state;
        if (durable(current)) {
            state = stateName(current);
        } else if ("CLOSED".equals(current.eventStatus())) {
            state = "CLOSED";
        } else if (soldOut(current)) {
            state = "SOLD_OUT";
        } else if (terminal(current)) {
            state = current.state();
        } else if (!redisAvailable && "OPEN".equals(current.eventStatus())) {
            state = "UNAVAILABLE";
        } else {
            state = fallback == null ? "NONE" : fallback;
        }
        return view(state, current, redisAvailable, null);
    }

    private boolean soldOut(CurrentReservation current) {
        return current.bookedCount() >= current.capacity();
    }

    boolean availableAndWithinLimit(UUID userId, String operation, int limit) {
        long retryAfter;
        try {
            retryAfter = queue.rateLimit(userId, operation, limit);
        } catch (DataAccessException failure) {
            return false;
        }
        if (retryAfter > 0) {
            throw new QueueRateLimitException(Math.max(1, (retryAfter + 999) / 1_000));
        }
        return true;
    }

    private boolean durable(CurrentReservation current) {
        return "HELD".equals(current.state()) || "BOOKED".equals(current.state());
    }

    private boolean terminal(CurrentReservation current) {
        return "EXPIRED".equals(current.state()) || "CANCELLED".equals(current.state());
    }

    private String stateName(CurrentReservation current) {
        return "HELD".equals(current.state()) ? "ADMITTED" : current.state();
    }

    private ReservationSnapshot view(String state, CurrentReservation current, boolean queueAvailable, Long position) {
        boolean showHold = "ADMITTED".equals(state) || "EXPIRED".equals(state) || "CANCELLED".equals(state);
        return new ReservationSnapshot(state, position, showHold ? current.holdId() : null,
                current.bookingId(), showHold ? current.expiresAt() : null, current.serverTime(), queueAvailable,
                current.version());
    }

    static DomainException queueUnavailable() {
        return new DomainException(HttpStatus.SERVICE_UNAVAILABLE, "QUEUE_UNAVAILABLE",
                "The waiting room is temporarily unavailable. Please try again.");
    }
}
