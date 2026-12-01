package com.queuegate.waitingroom;

class QueueRateLimitException extends RuntimeException {
    private final long retryAfter;

    QueueRateLimitException(long retryAfter) {
        super("Too many requests. Please wait before trying again.");
        this.retryAfter = retryAfter;
    }

    long retryAfter() {
        return retryAfter;
    }
}
