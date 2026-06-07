package com.queuegate.events;

import java.time.Instant;
import java.util.UUID;

public record EventView(
    UUID id, String name, String description, String location, String category, String artwork,
    Instant eventAt, Instant opensAt, int holdDurationSeconds, int capacity, int heldCount,
    int bookedCount, int available, String status, long version
) {}
