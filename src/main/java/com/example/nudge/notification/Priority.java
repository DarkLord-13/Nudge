package com.example.nudge.notification;

import java.time.Duration;

/** Delivery budgets and unknown-outcome waiting periods for each priority. */
public enum Priority {
    HIGH(3, Duration.ofMinutes(2), Duration.ofSeconds(10)),
    NORMAL(5, Duration.ofHours(1), Duration.ofMinutes(1)),
    LOW(6, Duration.ofHours(24), Duration.ofMinutes(5));

    private final int maxAttempts;
    private final Duration lifetime;
    private final Duration unknownWait;

    Priority(int maxAttempts, Duration lifetime, Duration unknownWait) {
        this.maxAttempts = maxAttempts;
        this.lifetime = lifetime;
        this.unknownWait = unknownWait;
    }

    public int maxAttempts() { return maxAttempts; }
    public Duration lifetime() { return lifetime; }
    public Duration unknownWait() { return unknownWait; }
}
