package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;

import java.time.OffsetDateTime;

/** Durable queue intent committed in the same transaction as its notification. */
@Entity
@Table(name = "outbox")
public class OutboxEntry {
    @Getter
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Getter
    @Column(columnDefinition = "char(26)")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
    private String notificationId;

    @Getter
    @Column(name = "created_at_n")
    private OffsetDateTime notificationCreatedAt;

    @Getter
    private String priority;

    private String status;

    private int publishAttempts;

    private OffsetDateTime nextAttemptAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime publishedAt;

    protected OutboxEntry() {
    }

    public OutboxEntry(Notification notification, OffsetDateTime dueAt, OffsetDateTime now) {
        notificationId = notification.getId();
        notificationCreatedAt = notification.getCreatedAt();
        priority = notification.getPriority().name();
        status = "NEW";
        nextAttemptAt = dueAt;
        createdAt = now;
    }
}