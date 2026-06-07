package com.queuegate.events;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

public record EventInput(
    @NotBlank @Size(max = 150) String name,
    @Size(max = 3500) String description,
    @Size(max = 180) String location,
    @Size(max = 80) String category,
    @Pattern(regexp = "(?:afterhours|spectrum|sunset|future)?",
        message = "Select an available cover.") String artwork,
    Instant eventAt,
    @NotNull Instant opensAt,
    @NotNull @Min(30) @Max(3600) Integer holdDurationSeconds,
    @NotNull @Min(1) @Max(1_000_000) Integer capacity
) {
    @AssertTrue(message = "Event time must be on or after reservation opening.")
    public boolean isEventTimingValid() {
        return eventAt == null || opensAt == null || !eventAt.isBefore(opensAt);
    }
}
