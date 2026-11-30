package com.example.nudge.persistence;

import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.notification.Priority;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import com.example.nudge.common.Recipient;

/**
 * Delivery aggregate. Mutations of existing rows require a repository write lock.
 *
 * <p>The monotonically increasing claim number fences late worker results from a newer attempt.
 * Recipient and rendered content are always encrypted before constructing this entity.
 */
@Entity
@Table(name = "notifications")
public class Notification {
    @EmbeddedId
    private NotificationId id;
    private UUID tenantId;
    private String channel;
    @Enumerated(EnumType.STRING)
    private Priority priority;
    private boolean sensitive;
    private byte[] recipientEnc;
    private byte[] recipientHash;
    private String recipientMasked;
    private UUID templateVersionId;
    private UUID senderIdentityId;
    private byte[] contentEnc;
    @Enumerated(EnumType.STRING)
    private NotificationStatus status;
    private String statusReason;
    private int claims;
    private int attempts;
    private int deferrals;
    private int maxAttempts;
    private OffsetDateTime giveUpAt;
    private OffsetDateTime leaseUntil;
    private OffsetDateTime stuckAfter;
    private String clientIdemKey;
    private OffsetDateTime finalAt;
    private OffsetDateTime updatedAt;

    protected Notification() {
    }

    public Notification(String value, UUID tenantId, String channel, Priority priority, boolean sensitive,
                        byte[] recipientEnc, byte[] recipientHash, String recipientMasked,
                        UUID templateVersionId, UUID senderIdentityId, byte[] contentEnc,
                        String idempotencyKey, OffsetDateTime now) {
        id = new NotificationId(value, now);
        this.tenantId = tenantId;
        this.channel = channel;
        this.priority = priority;
        this.sensitive = sensitive;
        this.recipientEnc = recipientEnc;
        this.recipientHash = recipientHash;
        this.recipientMasked = recipientMasked;
        this.templateVersionId = templateVersionId;
        this.senderIdentityId = senderIdentityId;
        this.contentEnc = contentEnc;
        clientIdemKey = idempotencyKey;
        maxAttempts = priority.maxAttempts();
        giveUpAt = now.plus(priority.lifetime());
        status = NotificationStatus.QUEUED;
        stuckAfter = now.plusMinutes(2);
        updatedAt = now;
    }

    public NotificationId getKey() { return id; }
    public String getId() { return id.getValue(); }
    public OffsetDateTime getCreatedAt() { return id.getCreatedAt(); }
    public UUID getTenantId() { return tenantId; }
    public String getChannel() { return channel; }
    public Priority getPriority() { return priority; }
    public boolean isSensitive() { return sensitive; }
    public byte[] getRecipientEnc() { return recipientEnc; }
    public byte[] getRecipientHash() { return recipientHash; }
    public String getRecipientMasked() { return recipientMasked; }
    public UUID getTemplateVersionId() { return templateVersionId; }
    public UUID getSenderIdentityId() { return senderIdentityId; }
    public byte[] getContentEnc() { return contentEnc; }
    public NotificationStatus getStatus() { return status; }
    public String getStatusReason() { return statusReason; }
    public int getClaims() { return claims; }
    public int getAttempts() { return attempts; }
    public int getDeferrals() { return deferrals; }
    public int getMaxAttempts() { return maxAttempts; }
    public OffsetDateTime getGiveUpAt() { return giveUpAt; }
    public OffsetDateTime getFinalAt() { return finalAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }

    public boolean claim(OffsetDateTime now, Duration lease) {
        if (status != NotificationStatus.QUEUED) {
            return false;
        }
        status = NotificationStatus.CLAIMED;
        leaseUntil = now.plus(lease);
        stuckAfter = leaseUntil;
        claims++;
        attempts++;
        updatedAt = now;
        return true;
    }

    public boolean ownsClaim(int claim) {
        return claims == claim && (status == NotificationStatus.CLAIMED || status == NotificationStatus.SENDING);
    }

    public boolean startSending(int claim, OffsetDateTime now) {
        if (!ownsClaim(claim) || status != NotificationStatus.CLAIMED || !leaseUntil.isAfter(now)) {
            return false;
        }
        status = NotificationStatus.SENDING;
        stuckAfter = now.plus(priority.unknownWait());
        updatedAt = now;
        return true;
    }

    public boolean markSent(OffsetDateTime now) {
        if (status.isFinal() || status == NotificationStatus.SENT) {
            return false;
        }
        status = NotificationStatus.SENT;
        stuckAfter = now.plusHours(1);
        updatedAt = now;
        return true;
    }

    public boolean complete(NotificationStatus finalStatus, String reason, OffsetDateTime now) {
        if (!finalStatus.isFinal()) {
            throw new IllegalArgumentException("Completion requires a final status");
        }
        if (status.isFinal()) {
            return false;
        }
        status = finalStatus;
        statusReason = reason;
        finalAt = now;
        contentEnc = null;
        leaseUntil = null;
        stuckAfter = now;
        updatedAt = now;
        return true;
    }

    public void defer(OffsetDateTime now, Duration delay) {
        status = NotificationStatus.QUEUED;
        leaseUntil = null;
        attempts = Math.max(0, attempts - 1);
        deferrals++;
        stuckAfter = now.plus(delay);
        updatedAt = now;
    }

    public void recoverExpiredClaim(OffsetDateTime now) {
        if (status != NotificationStatus.CLAIMED) {
            throw new IllegalStateException("Only claimed notifications can release an expired lease");
        }
        attempts = Math.max(0, attempts - 1);
        requeue(now);
    }

    public void requeue(OffsetDateTime now) {
        status = NotificationStatus.QUEUED;
        leaseUntil = null;
        stuckAfter = now.plusMinutes(2);
        updatedAt = now;
    }

    public void awaitCallback(OffsetDateTime now) {
        stuckAfter = now.plusHours(24);
        updatedAt = now;
    }

    public void eraseContent() { contentEnc = null; }
}
