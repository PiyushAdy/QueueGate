package com.queuegate.events;

import com.queuegate.auth.Identity;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class EventController {
    private final EventService events;

    EventController(EventService events) {
        this.events = events;
    }

    @GetMapping("/api/events")
    List<EventView> listing() {
        return events.publicEvents();
    }

    @GetMapping("/api/events/{id}")
    EventView event(@PathVariable UUID id) {
        return events.publicEvent(id);
    }

    @GetMapping("/api/organizer/events")
    List<EventView> owned(@AuthenticationPrincipal Identity identity) {
        return events.organizerEvents(identity.id());
    }

    @GetMapping("/api/organizer/events/{id}")
    EventView ownedEvent(@AuthenticationPrincipal Identity identity, @PathVariable UUID id) {
        return events.organizerEvent(identity.id(), id);
    }

    @PostMapping("/api/events")
    @ResponseStatus(HttpStatus.CREATED)
    EventView create(@AuthenticationPrincipal Identity identity, @Valid @RequestBody EventInput input) {
        return events.create(identity.id(), input);
    }

    @PatchMapping("/api/events/{id}")
    EventView edit(@AuthenticationPrincipal Identity identity, @PathVariable UUID id, @Valid @RequestBody EventInput input) {
        return events.edit(identity.id(), id, input);
    }

    @PostMapping("/api/events/{id}/publish")
    EventView publish(@AuthenticationPrincipal Identity identity, @PathVariable UUID id) {
        return events.publish(identity.id(), id);
    }

    @PostMapping("/api/events/{id}/close")
    EventView close(@AuthenticationPrincipal Identity identity, @PathVariable UUID id) {
        return events.close(identity.id(), id);
    }
}
