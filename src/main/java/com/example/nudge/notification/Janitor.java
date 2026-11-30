package com.example.nudge.notification;

import com.example.nudge.persistence.AttemptRepository;
import com.example.nudge.persistence.Notification;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxEntry;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.RetentionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import com.example.nudge.common.DeliveryMetrics;
import com.example.nudge.webhook.WebhookEventService;
import java.time.OffsetDateTime;
import java.util.function.BiConsumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Periodically cleans up notification work that was left unfinished.
 *
 * <p>For example, if the app stops while a notification is waiting in the queue, this class can
 * put it back in the queue. If sending had already started, the provider may have received it,
 * so the Janitor marks the result as unknown instead of sending it again and risking a duplicate.
 * It also removes old data according to the retention periods configured here.
 */
@Slf4j
@RequiredArgsConstructor
@Component
@OnRole(RuntimeRole.API)
public class Janitor {
    private final NotificationRepository notifications;
    private final AttemptRepository attempts;
    private final OutboxRepository outbox;
    private final RetentionRepository retention;
    private final TenantRepository tenants;
    private final WebhookEventService webhooks;
    private final TransactionTemplate transactions;
    private final DeliveryMetrics metrics;

    @Value("${notify.janitor.batch-size:200}")
    private final int batchSize;

    /**
     * Checks for stuck notifications, handles expired work, and removes old data.
     *
     * <p>This runs repeatedly on the API application, in batches so one cleanup pass does not
     * lock too many database rows at once.
     */
    @Scheduled(fixedDelayString = "${notify.janitor.interval:10000}")
    public void run() {
        recover(NotificationStatus.CLAIMED, (notification, now) -> {
            notification.recoverExpiredClaim(now);
            enqueue(notification, now);
            log.info("Recovered expired notification claim {}", notification.getId());
        });

        recover(NotificationStatus.SENDING, this::recoverUnknownOutcome);

        recover(NotificationStatus.QUEUED, this::recoverQueued);

        recover(NotificationStatus.SENT, Notification::awaitCallback);

        transactions.executeWithoutResult(status -> notifications
                .lockContentForErasure(tenants.currentTime().minusDays(30), PageRequest.of(0, batchSize))
                .forEach(Notification::eraseContent));

        cleanRetention();
    }

    private void recover(NotificationStatus state, BiConsumer<Notification, OffsetDateTime> action) {
        transactions.executeWithoutResult(status -> {
            var now = tenants.currentTime();
            notifications.lockStuck(state, now, PageRequest.of(0, batchSize))
                    .forEach(notification -> action.accept(notification, now));
        });
    }

    private void recoverUnknownOutcome(Notification notification, OffsetDateTime now) {
        String reason = "PROVIDER_OUTCOME_UNKNOWN";
        attempts.findByNotificationIdAndAttemptNo(notification.getId(), notification.getClaims())
                .ifPresent(attempt -> attempt.recordOutcome("ABANDONED", null, reason, null, now));
        fail(notification, reason, now);

        metrics.unresolvedOutcome();
        log.warn("Provider outcome unresolved for notification {} attempt {}; not resending",
                notification.getId(), notification.getClaims());
    }

    private void recoverQueued(Notification notification, OffsetDateTime now) {
        if (!notification.getGiveUpAt().isAfter(now)) {
            fail(notification, "EXPIRED", now);
        } else if (!outbox.existsByNotificationIdAndStatus(notification.getId(), "NEW")) {
            notification.requeue(now);
            enqueue(notification, now);
        }
    }

    private void enqueue(Notification notification, OffsetDateTime now) {
        outbox.save(new OutboxEntry(notification, now, now));
    }

    private void fail(Notification notification, String reason, OffsetDateTime now) {
        if (notification.complete(NotificationStatus.FAILED, reason, now)) {
            outbox.cancelPending(notification.getId());
            webhooks.enqueue(notification.getTenantId(), notification.getId(), "FAILED", reason);
        }
    }

    private void cleanRetention() {
        transactions.executeWithoutResult(status -> retention.deletePublishedOutbox(tenants.currentTime().minusDays(1)));
        transactions.executeWithoutResult(status -> retention.deleteExpiredIdempotency(tenants.currentTime()));
        transactions.executeWithoutResult(status -> retention.deleteProcessedInbox(tenants.currentTime().minusDays(30)));
        transactions.executeWithoutResult(status -> retention.deleteCompletedWebhooks(tenants.currentTime().minusDays(30)));
        transactions.executeWithoutResult(status -> retention.deleteOldAttempts(tenants.currentTime().minusDays(365)));
    }
}
