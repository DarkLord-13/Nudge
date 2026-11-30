package com.example.nudge.callback;

import com.example.nudge.common.DeliveryMetrics;
import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.persistence.AttemptRepository;
import com.example.nudge.persistence.InboxEvent;
import com.example.nudge.persistence.InboxEventRepository;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.SuppressionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.webhook.WebhookEventService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.example.nudge.persistence.Attempt;

/** Applies inbox events monotonically; notification, attempt, suppression and webhook changes commit together. */
@Component
@OnRole(RuntimeRole.API)
public class CallbackProcessor {
    private static final Logger log = LoggerFactory.getLogger(CallbackProcessor.class);
    private final InboxEventRepository inbox;
    private final AttemptRepository attempts;
    private final NotificationRepository notifications;
    private final OutboxRepository outbox;
    private final SuppressionRepository suppressions;
    private final TenantRepository tenants;
    private final WebhookEventService webhooks;
    private final TransactionTemplate transactions;
    private final DeliveryMetrics metrics;

    public CallbackProcessor(InboxEventRepository inbox, AttemptRepository attempts,
                             NotificationRepository notifications, OutboxRepository outbox,
                             SuppressionRepository suppressions, TenantRepository tenants,
                             WebhookEventService webhooks, PlatformTransactionManager transactionManager,
                             DeliveryMetrics metrics) {
        this.inbox = inbox;
        this.attempts = attempts;
        this.notifications = notifications;
        this.outbox = outbox;
        this.suppressions = suppressions;
        this.tenants = tenants;
        this.webhooks = webhooks;
        transactions = new TransactionTemplate(transactionManager);
        this.metrics = metrics;
    }

    @Scheduled(fixedDelay = 1000)
    public void processBatch() {
        for (Long id : inbox.findUnprocessedIds(PageRequest.of(0, 100))) {
            try {
                transactions.executeWithoutResult(status -> inbox.lockUnprocessed(id).ifPresent(this::process));
            } catch (RuntimeException exception) {
                // Roll back this event without starving unrelated events later in the batch.
                log.error("Failed to process provider inbox event {}", id, exception);
            }
        }
    }

    private void process(InboxEvent event) {
        JsonNode payload = event.getPayload();
        boolean twilio = "twilio".equals(event.getSource());
        String eventName = text(payload, twilio ? "MessageStatus" : "event");
        var mapping = map(event.getSource(), eventName, payload);
        var now = tenants.currentTime();
        if (mapping == null) {
            event.markProcessed(now);
            return;
        }
        JsonNode correlation = twilio || payload.hasNonNull("notification_id") ? payload : payload.path("custom_args");
        String notificationId = text(correlation, twilio ? "nid" : "notification_id");
        int attemptNo = correlation.path(twilio ? "att" : "attempt_no").asInt(-1);
        String providerMessage = twilio ? text(payload, "MessageSid") : sendGridMessageId(payload);
        Optional<AttemptRepository.Reference> match = notificationId == null || attemptNo < 1
                ? Optional.empty() : attempts.correlate(event.getSource(), notificationId, attemptNo);
        if (match.isEmpty() && providerMessage != null) {
            match = attempts.correlateByProviderMessage(event.getSource(), providerMessage);
        }
        if (match.isEmpty()) {
            if (event.getReceivedAt().isBefore(now.minusHours(1))) {
                log.warn("Discarding unmatched provider event {}", event.getId());
                event.markProcessed(now);
            }
            return;
        }
        var reference = match.orElseThrow();
        var notification = notifications.lockByValue(reference.getNotificationId())
                .orElseThrow(() -> new IllegalStateException("Attempt references a missing notification"));
        var attempt = attempts.findByNotificationIdAndAttemptNo(reference.getNotificationId(), reference.getAttemptNo())
                .orElseThrow();
        var priorStatus = notification.getStatus();
        var acceptedAt = attempt.getAcceptedAt();
        if (mapping.attemptStatus() != null) {
            attempt.applyCallback(mapping.attemptStatus(), mapping.rank(), providerMessage, mapping.errorCode(), now);
        }
        boolean changed = false;
        if (mapping.notificationStatus() == NotificationStatus.SENT) {
            changed = notification.markSent(now);
        } else if (mapping.notificationStatus() != null) {
            changed = notification.complete(mapping.notificationStatus(), mapping.errorCode(), now);
        }
        if (mapping.notificationStatus() != null) {
            outbox.cancelPending(notification.getId());
        }
        if (changed) {
            if (mapping.notificationStatus() == NotificationStatus.SENT
                    || (mapping.notificationStatus() == NotificationStatus.DELIVERED
                    && priorStatus != NotificationStatus.SENT)) {
                metrics.providerAccepted(notification.getCreatedAt(), event.getReceivedAt());
            }
            if (mapping.notificationStatus() == NotificationStatus.DELIVERED && acceptedAt != null) {
                metrics.providerDelivered(acceptedAt, event.getReceivedAt());
            }
            webhooks.enqueue(notification.getTenantId(), notification.getId(),
                    mapping.notificationStatus().name(), mapping.errorCode());
        }
        if (mapping.suppressionReason() != null) {
            suppressions.addIfAbsent(notification.getTenantId(), notification.getChannel(),
                    notification.getRecipientHash(), mapping.suppressionReason());
        }
        event.markProcessed(now);
    }

    private EventMapping map(String source, String name, JsonNode payload) {
        if (name == null) {
            return null;
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        if ("twilio".equals(source)) {
            return switch (normalized) {
                case "queued", "accepted", "sending", "sent" -> sent();
                case "delivered" -> new EventMapping("DELIVERED", NotificationStatus.DELIVERED, 5, null);
                case "undelivered", "failed" -> new EventMapping("FAILED", NotificationStatus.FAILED, 5,
                        "21610".equals(text(payload, "ErrorCode")) ? "UNSUBSCRIBE" : null);
                default -> null;
            };
        }
        return switch (normalized) {
            case "processed", "deferred", "blocked" -> sent();
            case "delivered", "spamreport" -> new EventMapping("DELIVERED", NotificationStatus.DELIVERED, 5,
                    normalized.equals("spamreport") ? "COMPLAINT" : null);
            case "bounce" -> {
                boolean hard = payload.path("type").asText("").equalsIgnoreCase("hard")
                        || payload.path("status").asText("").startsWith("5.");
                yield hard ? new EventMapping("FAILED", NotificationStatus.FAILED, 5, "HARD_BOUNCE") : sent();
            }
            case "dropped" -> new EventMapping("FAILED", NotificationStatus.FAILED, 5, null);
            case "unsubscribe" -> new EventMapping(null, null, 0, "UNSUBSCRIBE");
            default -> null;
        };
    }

    private EventMapping sent() {
        return new EventMapping("SENT", NotificationStatus.SENT, 4, null);
    }

    private String sendGridMessageId(JsonNode payload) {
        String message = text(payload, "sg_message_id");
        return message == null ? null : message.split("\\.", 2)[0];
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private record EventMapping(String attemptStatus, NotificationStatus notificationStatus, int rank,
                                 String suppressionReason) {
        String errorCode() {
            return "FAILED".equals(attemptStatus) ? "PROVIDER_REJECTED" : null;
        }
    }
}
