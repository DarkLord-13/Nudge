package com.example.nudge.notification;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.common.ApiException;
import com.example.nudge.common.Recipient;
import com.example.nudge.persistence.IdempotencyKey;
import com.example.nudge.persistence.IdempotencyKeyRepository;
import com.example.nudge.persistence.Notification;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxEntry;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.Plan;
import com.example.nudge.persistence.SenderIdentityRepository;
import com.example.nudge.persistence.Suppression;
import com.example.nudge.persistence.SuppressionRepository;
import com.example.nudge.persistence.TemplateRepository;
import com.example.nudge.persistence.TemplateVersion;
import com.example.nudge.persistence.TemplateVersionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.persistence.UsageCounter;
import com.example.nudge.persistence.UsageCounterRepository;
import com.example.nudge.security.CryptoService;
import com.example.nudge.template.TemplateRenderer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.f4b6a3.ulid.UlidCreator;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Accepts notification requests and prepares them for delivery.
 *
 * <p>This is the "front door" for creating a notification. It checks the tenant and plan, confirms
 * the recipient and sender, renders the template, reserves monthly quota, saves the notification,
 * and places it on the outbox queue. If the same idempotency key is sent again, the original
 * notification is returned instead of creating a duplicate.
 */
@Service
@RequiredArgsConstructor
public class AcceptService {
    private final TenantRepository tenants;
    private final IdempotencyKeyRepository idempotency;
    private final TemplateRepository templates;
    private final TemplateVersionRepository versions;
    private final SenderIdentityRepository senders;
    private final SuppressionRepository suppressions;
    private final UsageCounterRepository usage;
    private final NotificationRepository notifications;
    private final OutboxRepository outbox;
    private final TemplateRenderer renderer;
    private final ObjectMapper objectMapper;
    private final CryptoService crypto;

    /**
     * Accepts a notification request as one database transaction.
     *
     * <p>A request is processed only once for a given tenant and idempotency key. Sending the same
     * key and request again returns the earlier result. Sending the same key with different data
     * returns a conflict. The tenant lock prevents simultaneous requests from bypassing plan or
     * quota limits.
     *
     * @param idempotencyKey unique key used to recognize a repeated request
     * @param request notification details, including channel, recipient, template, and variables
     * @return the accepted notification's ID, status, and effective priority
     * @throws ApiException if the request is invalid or the tenant cannot accept it
     */
    @Transactional
    public AcceptedNotification accept(String idempotencyKey, CreateNotificationRequest request) {
        validate(idempotencyKey, request);

        UUID tenantId = TenantContext.requireTenantId();
        var tenant = tenants.lockById(tenantId).orElseThrow(() ->
                new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN_PLAN", "Tenant is unavailable."));
        OffsetDateTime now = tenants.currentTime();
        byte[] fingerprint = requestHash(request);

        IdempotencyKey key = idempotency.findById(new IdempotencyKey.Key(tenantId, idempotencyKey)).orElse(null);
        if (key != null && !key.isExpired(now)) {
            return replay(key, fingerprint);
        }

        Plan plan = tenant.getPlan();
        if (!tenant.isActive() || !plan.allows(request.channel().name())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN_PLAN", "The tenant plan does not allow this channel.");
        }

        String recipient = Recipient.normalize(request.channel().name(), request.to());
        byte[] recipientHash = crypto.recipientHash(recipient);
        if (suppressions.existsById(new Suppression.Key(tenantId, request.channel().name(), recipientHash))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "RECIPIENT_SUPPRESSED",
                    "The recipient is suppressed for this channel.");
        }

        var template = templates.findByTenantIdAndName(tenantId, request.template())
                .filter(t -> t.getChannel().equals(request.channel().name())).orElseThrow(this::templateNotFound);
        TemplateVersion version = publishedVersion(template.getId(), template.getLiveVersionId(), request.version());
        String content = renderer.render(version, request.variables(), request.channel().name());

        UUID sender = verifiedSender(tenantId, request.channel().name(), request.sender());
        reserveQuota(tenantId, request.channel().name(), plan, now);
        Priority priority = effectivePriority(tenantId, request.priority(), plan, now);

        String notificationId = UlidCreator.getUlid().toString();
        var notification = notifications.save(
                new Notification(
                        notificationId, tenantId, request.channel().name(), priority, template.isSensitive(),
                        crypto.encrypt(recipient), recipientHash, Recipient.mask(request.channel().name(), recipient),
                        version.getId(), sender, crypto.encrypt(content), idempotencyKey, now
                )
        );

        if (key == null) {
            idempotency.save(new IdempotencyKey(tenantId, idempotencyKey, notificationId, fingerprint, now));
        } else {
            key.renew(notificationId, fingerprint, now);
        }

        outbox.save(new OutboxEntry(notification, now, now));

        return accepted(notification);
    }

    /**
     * Handles a repeated request with an existing idempotency key.
     *
     * @param key stored idempotency record
     * @param fingerprint hash of the new request
     * @return the original accepted notification
     * @throws ApiException if the fingerprint differs from the original request
     */
    private AcceptedNotification replay(IdempotencyKey key, byte[] fingerprint) {
        if (!MessageDigest.isEqual(fingerprint, key.getRequestHash())) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "This idempotency key was already used with a different request.");
        }

        return accepted(notifications.findByIdValue(key.getNotificationId())
                .orElseThrow(() -> new IllegalStateException("Idempotency key references a missing notification")));
    }

    /** Finds the requested published template version, or the template's live published version. */
    private @NotNull TemplateVersion publishedVersion(UUID templateId, UUID liveVersionId, Integer requested) {
        var version = requested == null
                ? (liveVersionId == null ? java.util.Optional.<TemplateVersion>empty() : versions.findById(liveVersionId))
                : versions.findByTemplateIdAndVersionNo(templateId, requested);
        return version.filter(TemplateVersion::isPublished).orElseThrow(this::templateNotFound);
    }

    /** Returns the ID of a verified sender, or {@code null} when no sender was specified. */
    private UUID verifiedSender(UUID tenantId, String channel, String sender) {
        if (sender == null || sender.isBlank()) {
            return null;
        }

        return senders.findByTenantIdAndChannelAndValueAndStatus(tenantId, channel, sender, "VERIFIED")
                .orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "SENDER_NOT_VERIFIED",
                        "The requested sender is not verified for this tenant.")).getId();
    }

    /** Adds one use to the tenant's monthly and channel-specific usage counters. */
    private void reserveQuota(UUID tenant, String channel, @NotNull Plan plan, OffsetDateTime now) {
        String month = YearMonth.from(now).toString();
        if (usage.totalUsed(tenant, month) >= plan.getMonthlyQuota()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "QUOTA_EXCEEDED", "Monthly notification quota exceeded.");
        }

        UsageCounter.Key usageKey = new UsageCounter.Key(tenant, month, channel);
        var counter = usage.findById(usageKey).orElseGet(() -> usage.save(new UsageCounter(tenant, month, channel)));
        counter.increment();
    }

    /**
     * Determines the notification priority and lowers a HIGH priority request if the tenant has
     * reached its monthly high-priority limit.
     */
    private Priority effectivePriority(UUID tenant, Priority requested, Plan plan, OffsetDateTime now) {
        Priority priority = requested == null ? Priority.NORMAL : requested;
        OffsetDateTime monthStart = now.withDayOfMonth(1).toLocalDate().atStartOfDay().atOffset(now.getOffset());
        if (priority == Priority.HIGH
                && notifications.countByPrioritySince(tenant, Priority.HIGH, monthStart) >= plan.highPriorityLimit()) {
            return Priority.NORMAL;
        }

        return priority;
    }

    /** Builds a stable hash of request fields so repeated requests can be compared safely. */
    private byte[] requestHash(CreateNotificationRequest request) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("channel", request.channel().name());
        canonical.put("to", request.to());
        canonical.put("priority", request.priority() == null ? null : request.priority().name());
        canonical.put("template", request.template());
        canonical.put("version", request.version());
        canonical.put("variables", request.variables() == null ? Map.of() : new TreeMap<>(request.variables()));
        canonical.put("sender", request.sender());
        try {
            return CryptoService.sha256(objectMapper.writeValueAsBytes(canonical));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to canonicalize request", exception);
        }
    }

    /** Checks the idempotency key; request fields are validated by CreateNotificationRequest. */
    private void validate(String key, CreateNotificationRequest request) {
        if (key == null || !key.matches("[\\x21-\\x7E]{1,255}")) {
            throw invalid("A printable Idempotency-Key header is required.");
        }

        Recipient.normalize(request.channel().name(), request.to());
    }

    /** Converts a saved notification into the small response returned to an API caller. */
    private AcceptedNotification accepted(Notification notification) {
        return new AcceptedNotification(
                notification.getId(),
                notification.getStatus().name(),
                notification.getPriority().name()
        );
    }

    private ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    private ApiException templateNotFound() {
        return new ApiException(HttpStatus.BAD_REQUEST, "TEMPLATE_NOT_FOUND", "Published template was not found.");
    }


    /**
     * Short result returned after a notification is accepted.
     *
     * @param id unique notification ID
     * @param status current status of the notification
     * @param priority final priority after plan limits are applied
     */
    public record AcceptedNotification(String id, String status, String priority) {
    }

}
