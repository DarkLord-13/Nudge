package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;

/** One provider interaction; callback updates may advance, but never regress, its status. */
@Entity
@Table(name = "attempts")
public class Attempt {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(columnDefinition = "char(26)")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
    private String notificationId;
    private int attemptNo;
    @Column(name = "provider_id")
    private String provider;
    private String providerMessageId;
    private String status;
    private String errorCode;
    private String errorDetail;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    protected Attempt() {
    }

    public Attempt(String notificationId, int attemptNo, String provider, OffsetDateTime now) {
        this.notificationId = notificationId;
        this.attemptNo = attemptNo;
        this.provider = provider;
        status = "SENDING";
        createdAt = now;
        updatedAt = now;
    }

    public String getNotificationId() { return notificationId; }
    public int getAttemptNo() { return attemptNo; }
    public String getProvider() { return provider; }
    public String getProviderMessageId() { return providerMessageId; }
    public String getStatus() { return status; }
    public String getErrorCode() { return errorCode; }
    public OffsetDateTime getCreatedAt() { return createdAt; }

    /** Acceptance is timestamped on the attempt, not the notification's mutable update timestamp. */
    public OffsetDateTime getAcceptedAt() {
        return "SENT".equals(status) ? updatedAt : null;
    }

    public void recordOutcome(String nextStatus, String messageId, String code, String detail, OffsetDateTime now) {
        if (!"SENDING".equals(status)) {
            return;
        }
        status = nextStatus;
        providerMessageId = messageId;
        errorCode = code;
        errorDetail = detail == null ? null : detail.substring(0, Math.min(500, detail.length()));
        updatedAt = now;
    }

    public void applyCallback(String nextStatus, int rank, String messageId, String code, OffsetDateTime now) {
        int currentRank = switch (status) {
            case "SENT" -> 4;
            case "DELIVERED", "FAILED" -> 5;
            default -> 3;
        };
        if (currentRank < rank) {
            status = nextStatus;
            errorCode = code;
            if (providerMessageId == null) {
                providerMessageId = messageId;
            }
            updatedAt = now;
        }
    }
}
