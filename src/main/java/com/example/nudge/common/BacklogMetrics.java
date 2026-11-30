package com.example.nudge.common;

import com.example.nudge.common.RuntimeRole.OnRole;
import com.example.nudge.notification.Priority;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.persistence.WebhookDeliveryRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Samples durable backlog age without adding database work to Prometheus scrapes. */
@Component
@OnRole(RuntimeRole.API)
public class BacklogMetrics {
    private final Map<Priority, AtomicLong> outboxAges = new EnumMap<>(Priority.class);
    private final AtomicLong webhookAge = new AtomicLong();
    private final AtomicLong sampledAt = new AtomicLong();
    private final OutboxRepository outbox;
    private final WebhookDeliveryRepository webhooks;
    private final TenantRepository database;

    public BacklogMetrics(MeterRegistry registry, OutboxRepository outbox, WebhookDeliveryRepository webhooks,
                          TenantRepository database) {
        this.outbox = outbox;
        this.webhooks = webhooks;
        this.database = database;
        for (Priority priority : Priority.values()) {
            var age = new AtomicLong();
            outboxAges.put(priority, age);
            Gauge.builder("nudge.outbox.oldest.ready", age, AtomicLong::get)
                    .baseUnit("seconds").tag("priority", priority.name()).register(registry);
        }
        Gauge.builder("nudge.webhook.oldest.due", webhookAge, AtomicLong::get)
                .baseUnit("seconds").register(registry);
        Gauge.builder("nudge.backlog.sample.timestamp", sampledAt, AtomicLong::get)
                .baseUnit("seconds").register(registry);
    }

    /** Reports time since eligibility, so future retries are not counted as overdue. */
    @Scheduled(fixedDelayString = "${notify.metrics.backlog-interval:15000}")
    public void sample() {
        var now = database.currentTime();
        var sampleTime = now.toInstant();
        outboxAges.forEach((priority, age) -> age.set(secondsSince(
                outbox.oldestReadyAt(priority.name(), now).orElse(sampleTime), sampleTime)));
        webhookAge.set(secondsSince(webhooks.oldestDueAt(now).orElse(sampleTime), sampleTime));
        sampledAt.set(sampleTime.getEpochSecond());
    }

    private static long secondsSince(Instant from, Instant now) {
        return Duration.between(from, now).toSeconds();
    }
}
