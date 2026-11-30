package com.example.nudge.common;

import com.example.nudge.provider.ProviderGateway.SendOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Delivery telemetry with bounded labels; business outcomes are counted only after commit. */
@Component
public class DeliveryMetrics {
    private final MeterRegistry registry;
    private final Counter unresolved;

    public DeliveryMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.unresolved = registry.counter("nudge.delivery.unresolved");
    }

    /** Times the provider boundary, including exceptions that leave the send outcome uncertain. */
    public SendOutcome providerCall(String provider, Supplier<SendOutcome> call) {
        var sample = Timer.start(registry);
        String outcome = "exception";
        try {
            var result = call.get();
            outcome = result.getClass().getSimpleName().toLowerCase(Locale.ROOT);
            return result;
        } finally {
            sample.stop(registry.timer("nudge.provider.call", "provider", provider, "outcome", outcome));
        }
    }

    public void providerAccepted(OffsetDateTime created, OffsetDateTime accepted) {
        afterCommit(() -> record("nudge.delivery.acceptance", created.toInstant(), accepted.toInstant()));
    }

    public void providerDelivered(OffsetDateTime accepted, OffsetDateTime delivered) {
        afterCommit(() -> record("nudge.delivery.confirmation", accepted.toInstant(), delivered.toInstant()));
    }

    public void unresolvedOutcome() {
        afterCommit(unresolved::increment);
    }

    public void queueLag(Instant published, Instant consumed) {
        record("nudge.queue.lag", published, consumed);
    }

    private void record(String name, Instant from, Instant to) {
        var elapsed = Duration.between(from, to);
        if (!elapsed.isNegative()) {
            registry.timer(name).record(elapsed);
        }
    }

    private void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
