package com.queuegate.waitingroom;

import java.util.Map;
import java.util.UUID;

import com.queuegate.auth.Identity;
import com.queuegate.core.DomainException;
import com.queuegate.events.EventService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/events/{eventId}")
class WaitingRoomController {
    private final WaitingRoomService waitingRoom;
    private final EventService events;
    private final StatusStreams streams;

    WaitingRoomController(WaitingRoomService waitingRoom, EventService events, StatusStreams streams) {
        this.waitingRoom = waitingRoom;
        this.events = events;
        this.streams = streams;
    }

    @PostMapping("/queue")
    ReservationSnapshot join(@AuthenticationPrincipal Identity identity, @PathVariable UUID eventId) {
        return waitingRoom.join(eventId, participant(identity));
    }

    @DeleteMapping("/queue")
    ReservationSnapshot leave(@AuthenticationPrincipal Identity identity, @PathVariable UUID eventId) {
        return waitingRoom.leave(eventId, participant(identity));
    }

    @GetMapping("/me")
    ResponseEntity<ReservationSnapshot> snapshot(@AuthenticationPrincipal Identity identity, @PathVariable UUID eventId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(waitingRoom.snapshot(eventId, participant(identity)));
    }

    @GetMapping(value = "/me/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> connect(@AuthenticationPrincipal Identity identity, @PathVariable UUID eventId) {
        UUID userId = participant(identity);
        events.publicEvent(eventId);
        if (!waitingRoom.availableAndWithinLimit(userId, "stream", 30)) {
            throw WaitingRoomService.queueUnavailable();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Accel-Buffering", "no").body(streams.connect(eventId, userId));
    }

    @ExceptionHandler(QueueRateLimitException.class)
    ResponseEntity<Map<String, String>> rateLimited(QueueRateLimitException exception) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(exception.retryAfter()))
                .body(Map.of("code", "RATE_LIMITED", "message", exception.getMessage()));
    }

    private UUID participant(Identity identity) {
        if (identity == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "Sign in to continue.");
        }
        if (!"PARTICIPANT".equals(identity.role())) {
            throw new DomainException(HttpStatus.FORBIDDEN, "PARTICIPANT_REQUIRED", "A participant account is required.");
        }
        return identity.id();
    }
}
