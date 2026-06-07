package com.queuegate.waitingroom;

import java.time.Instant;
import java.util.UUID;

record ReservationSnapshot(String state, Long position, UUID holdId, UUID bookingId,
                           Instant expiresAt, Instant serverTime, boolean queueAvailable, long version) {
}
