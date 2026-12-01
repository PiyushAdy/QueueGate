package com.queuegate.reservations;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "queuegate.expiry.enabled", havingValue = "true", matchIfMissing = true)
class ExpiryWorker {
    private final ReservationService reservations;
    private final int batchSize;

    ExpiryWorker(ReservationService reservations, @Value("${queuegate.expiry.batch-size:50}") int batchSize) {
        this.reservations = reservations;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${queuegate.expiry.delay-ms:1000}")
    void expireDueHolds() {
        for (var holdId : reservations.dueHolds(batchSize)) {
            reservations.expire(holdId);
        }
    }
}
