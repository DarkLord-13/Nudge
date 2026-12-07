package com.example.nudge.worker;

import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.common.DeliveryMetrics;
import com.example.nudge.outbox.OutboxPublisher.MessagePayload;
import com.example.nudge.persistence.Attempt;
import com.example.nudge.persistence.AttemptRepository;
import com.example.nudge.persistence.Notification;
import com.example.nudge.persistence.NotificationId;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxEntry;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.SenderIdentityRepository;
import com.example.nudge.persistence.Suppression;
import com.example.nudge.persistence.SuppressionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.provider.ProviderGateway;
import com.example.nudge.provider.Providers;
import com.example.nudge.security.CryptoService;
import com.example.nudge.webhook.WebhookEventService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.function.Consumer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import static com.example.nudge.worker.PreflightFailureCodes.*;

/**
 * Claims and delivers one notification without holding a database transaction during provider I/O.
 * Every outcome is fenced by the original claim number, so late workers cannot overwrite retries.
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class NotificationDeliveryService {
    private final NotificationRepository notifications;
    private final AttemptRepository attempts;
    private final TenantRepository tenants;
    private final SenderIdentityRepository senders;
    private final SuppressionRepository suppressions;
    private final OutboxRepository outbox;
    private final WebhookEventService webhooks;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;
    private final CryptoService crypto;
    private final ProviderGateway provider;
    private final DeliveryMetrics metrics;

    @Value("${notify.senders.email:}")
    private String emailFrom;
    @Value("${notify.senders.sms:}")
    private String smsFrom;
    @Value("${notify.worker.lease-seconds:60}")
    private Duration lease;


    /** Commits the attempt before calling the provider; a broker redelivery cannot repeat that call. */
    public void process(MessagePayload payload) {
        Notification job = transactions.execute(status -> {
            var notification = notifications.lockByKey(new NotificationId(payload.notificationId(), payload.createdAt()))
                    .orElse(null);
            return notification != null && notification.claim(tenants.currentTime(), lease) ? notification : null;
        });
        if (job == null) {
            return;
        }

        PreflightFailureCodes failure = preflightFailure(job);
        if (failure != null) {
            fail(job, String.valueOf(failure));
            return;
        }

        String providerId = "EMAIL".equals(job.getChannel())
                ? Providers.SEND_GRID.getProvider() : Providers.TWILIO.getProvider();
        ProviderGateway.SendRequest request;
        try {
            request = prepare(job, providerId);
        } catch (JsonProcessingException | IllegalArgumentException | IllegalStateException exception) {
            log.error("Could not prepare provider request for notification {} attempt {} ({})",
                    job.getId(), job.getClaims(), exception.getClass().getSimpleName());
            defer(job, Duration.ofSeconds(10), "NOT_SENT", exception.getClass().getSimpleName());
            return;
        }

        boolean started = Boolean.TRUE.equals(transactions.execute(status -> {
            var current = notifications.lockByKey(job.getKey()).orElseThrow();
            if (!current.startSending(job.getClaims(), tenants.currentTime())) {
                return false;
            }
            attempts.save(new Attempt(job.getId(), job.getClaims(), providerId, tenants.currentTime()));
            return true;
        }));
        if (started) {
            handleOutcome(job, metrics.providerCall(providerId, () -> provider.send(request)));
        }
    }

    private @Nullable PreflightFailureCodes preflightFailure(@NotNull Notification job) {
        if (!tenants.findById(job.getTenantId()).orElseThrow().isActive()) {
            return TENANT_SUSPENDED;
        }
        if (!job.getGiveUpAt().isAfter(tenants.currentTime())) {
            return EXPIRED;
        }
        if (job.getAttempts() > job.getMaxAttempts()) {
            return RETRIES_EXHAUSTED;
        }
        if (suppressions.existsById(new Suppression.Key(job.getTenantId(), job.getChannel(), job.getRecipientHash()))) {
            return SUPPRESSED;
        }
        if (job.getSenderIdentityId() != null && senders.findById(job.getSenderIdentityId())
                .filter(sender -> sender.isVerifiedFor(job.getTenantId())).isEmpty()) {
            return SENDER_NOT_VERIFIED;
        }
        if (!java.util.List.of("EMAIL", "SMS").contains(job.getChannel())){
            return NO_PROVIDER;
        }

        return null;
    }

    @Contract("_, _ -> new")
    private ProviderGateway.@NotNull SendRequest prepare(@NotNull Notification job, String providerId) throws JsonProcessingException {
        JsonNode content = objectMapper.readTree(crypto.decrypt(job.getContentEnc()));
        String from = job.getSenderIdentityId() == null ? null
                : senders.findById(job.getSenderIdentityId()).orElseThrow().getValue();
        if (from == null || from.isBlank()) {
            from = "EMAIL".equals(job.getChannel()) ? emailFrom : smsFrom;
        }

        return new ProviderGateway.SendRequest(providerId, job.getChannel(), job.getId(), job.getClaims(),
                crypto.decrypt(job.getRecipientEnc()), from, content.path("subject").asText(""),
                content.path("text").asText(""), content.path("html").asText(""));
    }

    private void handleOutcome(Notification job, ProviderGateway.SendOutcome outcome) {
        if (outcome instanceof ProviderGateway.Accepted(String providerMessageId)) {
            withClaim(job, current -> {
                recordAttempt(job, "SENT", providerMessageId, null, null);
                var now = tenants.currentTime();
                if (current.markSent(now)) {
                    webhooks.enqueue(current.getTenantId(), current.getId(), "SENT", null);
                    metrics.providerAccepted(current.getCreatedAt(), now);
                }
            });
        } else if (outcome instanceof ProviderGateway.Rejected(
                String errorCode, String detail, boolean authenticationFailure
        )) {
            if (authenticationFailure) {
                defer(job, Duration.ofSeconds(30), "PROVIDER_AUTH", detail);
            } else {
                withClaim(job, current -> {
                    recordAttempt(job, "FAILED", null, errorCode, detail);
                    completeFailure(current, "PROVIDER_REJECTED");
                });
            }
        } else if (outcome instanceof ProviderGateway.Throttled(Duration retryAfter)) {
            defer(job, Duration.ofSeconds(Math.max(1, Math.min(3600, retryAfter.toSeconds()))),
                    "THROTTLED", "Provider rate limited.");
        } else if (outcome instanceof ProviderGateway.Deferred(String reason)) {
            defer(job, Duration.ofSeconds(30), reason, reason);
        } else if (outcome instanceof ProviderGateway.Unknown(String reason)) {
            // Leave SENDING intact: a callback may resolve the result before janitor recovery.
            withClaim(job, current -> recordAttempt(job, "SENDING", null, "UNKNOWN_OUTCOME", reason));
        }
    }

    private void defer(Notification job, Duration delay, String code, String detail) {
        withClaim(job, current -> {
            recordAttempt(job, "DEFERRED", null, code, detail);
            if (current.getDeferrals() >= 50) {
                completeFailure(current, "DEFERRALS_EXHAUSTED");
                return;
            }
            OffsetDateTime now = tenants.currentTime();
            current.defer(now, delay);
            outbox.save(new OutboxEntry(current, now.plus(delay), now));
        });
    }

    private void fail(Notification job, String reason) {
        withClaim(job, current -> {
            recordAttempt(job, "FAILED", null, reason, reason);
            completeFailure(current, reason);
        });
    }

    private void completeFailure(@NotNull Notification current, String reason) {
        if (current.complete(NotificationStatus.FAILED, reason, tenants.currentTime())) {
            outbox.cancelPending(current.getId());
            webhooks.enqueue(current.getTenantId(), current.getId(), "FAILED", reason);
        }
    }

    private void recordAttempt(@NotNull Notification job, String status, String message, String code, String detail) {
        attempts.findByNotificationIdAndAttemptNo(job.getId(), job.getClaims())
                .ifPresent(attempt -> attempt.recordOutcome(status, message, code, detail, tenants.currentTime()));
    }

    private void withClaim(Notification job, Consumer<Notification> action) {
        transactions.executeWithoutResult(status -> notifications.lockByKey(job.getKey())
                .filter(current -> current.ownsClaim(job.getClaims())).ifPresent(action));
    }
}
