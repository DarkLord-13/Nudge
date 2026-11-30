package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Persisted webhook payload; retries sign the exact serialized JSON body sent over HTTP. */
@Entity
@Table(name = "webhook_deliveries")
public class WebhookDelivery {
    @Id
    private UUID id;
    private UUID endpointId;
    private String eventId;
    @Column(columnDefinition = "char(26)")
    @JdbcTypeCode(SqlTypes.CHAR)
    private String notificationId;
    @JdbcTypeCode(SqlTypes.JSON)
    private String payload;
    private String status;
    private int tries;
    private OffsetDateTime nextTryAt;
    private String lastError;
    private OffsetDateTime createdAt;

    protected WebhookDelivery() {
    }

    public WebhookDelivery(UUID endpoint, String event, String notification, String payload, OffsetDateTime now) {
        id = UUID.randomUUID();
        endpointId = endpoint;
        eventId = event;
        notificationId = notification;
        this.payload = payload;
        status = "PENDING";
        nextTryAt = now;
        createdAt = now;
    }

    public UUID getId() { return id; }
    public UUID getEndpointId() { return endpointId; }
    public String getEventId() { return eventId; }
    public String getPayload() { return payload; }
    public int getTries() { return tries; }
}
