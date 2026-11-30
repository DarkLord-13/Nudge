package com.example.nudge.notification;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.Attempt;
import com.example.nudge.persistence.AttemptRepository;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.TemplateRepository;
import com.example.nudge.persistence.TemplateVersionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.webhook.WebhookEventService;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant-isolated status reads and cancellation with transactional webhook creation. */
@RequiredArgsConstructor
@Service
public class NotificationService {
    private final NotificationRepository notifications;
    private final AttemptRepository attempts;
    private final TemplateVersionRepository versions;
    private final TemplateRepository templates;
    private final OutboxRepository outbox;
    private final TenantRepository tenants;
    private final WebhookEventService webhooks;

    @Transactional(readOnly = true)
    public NotificationView status(String id) {
        var notification = notifications.findByIdValueAndTenantId(id, TenantContext.requireTenantId())
                .orElseThrow(this::notFound);

        Map<String, Object> template = Map.of();
        if (notification.getTemplateVersionId() != null) {
            template = versions.findById(notification.getTemplateVersionId())
                    .flatMap(version -> templates.findById(version.getTemplateId())
                            .map(named -> Map.<String, Object>of("name", named.getName(), "version", version.getVersionNo())))
                    .orElse(Map.of());
        }

        return new NotificationView(id, notification.getStatus(), notification.getStatusReason(), notification.getChannel(),
                notification.getPriority(), notification.isSensitive(), notification.getRecipientMasked(),
                notification.getCreatedAt(), notification.getUpdatedAt(), notification.getFinalAt(),
                notification.getStatus().isFinal(), template,
                attempts.findByNotificationIdOrderByAttemptNo(id).stream().map(AttemptView::from).toList());
    }

    /** A worker and cancellation compete for the same row lock; only a queued message is cancellable. */
    @Transactional
    public Map<String, String> cancel(String id) {
        var notification = notifications.lockByValue(id)
                .filter(n -> n.getTenantId().equals(TenantContext.requireTenantId())).orElseThrow(this::notFound);
        if (notification.getStatus() != NotificationStatus.QUEUED) {
            throw new ApiException(HttpStatus.CONFLICT, "NOT_CANCELLABLE",
                    "Notification is already " + notification.getStatus() + ".");
        }
        notification.complete(NotificationStatus.FAILED, "CANCELLED", tenants.currentTime());
        outbox.cancelPending(id);
        webhooks.enqueue(notification.getTenantId(), id, "FAILED", "CANCELLED");
        return Map.of("id", id, "status", "FAILED", "status_reason", "CANCELLED");
    }

    private ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Notification not found.");
    }


    public record NotificationView(String id, NotificationStatus status,
                                   @com.fasterxml.jackson.annotation.JsonProperty("status_reason") String statusReason,
                                   String channel, Priority priority, boolean sensitive,
                                   @com.fasterxml.jackson.annotation.JsonProperty("recipient_masked") String recipientMasked,
                                   @com.fasterxml.jackson.annotation.JsonProperty("created_at") OffsetDateTime createdAt,
                                   @com.fasterxml.jackson.annotation.JsonProperty("updated_at") OffsetDateTime updatedAt,
                                   @com.fasterxml.jackson.annotation.JsonProperty("final_at") OffsetDateTime finalAt,
                                   @com.fasterxml.jackson.annotation.JsonProperty("final") boolean finalStatus,
                                   Map<String, Object> template, List<AttemptView> attempts) {
    }

    public record AttemptView(@com.fasterxml.jackson.annotation.JsonProperty("attempt_no") int attemptNo, String provider, String status,
                              @com.fasterxml.jackson.annotation.JsonProperty("provider_message_id") String providerMessageId,
                              @com.fasterxml.jackson.annotation.JsonProperty("error_code") String errorCode,
                              @com.fasterxml.jackson.annotation.JsonProperty("created_at") OffsetDateTime createdAt) {
        static AttemptView from(Attempt attempt) {
            return new AttemptView(attempt.getAttemptNo(), attempt.getProvider(), attempt.getStatus(),
                    attempt.getProviderMessageId(), attempt.getErrorCode(), attempt.getCreatedAt());
        }
    }

}
