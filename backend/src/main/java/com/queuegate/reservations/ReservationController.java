package com.queuegate.reservations;

import com.queuegate.auth.Identity;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReservationController {
    private final ReservationService reservations;

    ReservationController(ReservationService reservations) {
        this.reservations = reservations;
    }

    @PostMapping("/api/holds/{id}/confirm")
    ReservationService.Receipt confirm(@AuthenticationPrincipal Identity identity,
        @PathVariable UUID id, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return reservations.confirm(identity.id(), id, key);
    }

    @PostMapping("/api/holds/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@AuthenticationPrincipal Identity identity, @PathVariable UUID id) {
        reservations.cancel(identity.id(), id);
    }

    @GetMapping("/api/bookings/{id}")
    ReservationService.Receipt receipt(@AuthenticationPrincipal Identity identity, @PathVariable UUID id) {
        return reservations.receipt(identity.id(), id);
    }

    @GetMapping("/api/me/bookings")
    List<ReservationService.Receipt> bookings(@AuthenticationPrincipal Identity identity) {
        return reservations.bookings(identity.id());
    }
}
