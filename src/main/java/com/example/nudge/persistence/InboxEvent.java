package com.example.nudge.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Verified, deduplicated provider event awaiting transactional processing. */
@Entity
@Table(name = "inbox_events")
public class InboxEvent {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String source;
    private String eventId;
    @JdbcTypeCode(SqlTypes.JSON)
    private JsonNode payload;
    private OffsetDateTime receivedAt;
    private OffsetDateTime processedAt;

    protected InboxEvent() {
    }

    public Long getId() { return id; }
    public String getSource() { return source; }
    public JsonNode getPayload() { return payload; }
    public OffsetDateTime getReceivedAt() { return receivedAt; }
    public void markProcessed(OffsetDateTime now) { processedAt = now; }
}
