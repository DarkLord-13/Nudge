package com.example.nudge.persistence;

import java.time.OffsetDateTime;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import com.example.nudge.persistence.Attempt;
import com.example.nudge.persistence.IdempotencyKey;
import com.example.nudge.persistence.InboxEvent;
import com.example.nudge.persistence.Notification;
import com.example.nudge.persistence.NotificationId;
import com.example.nudge.persistence.OutboxEntry;
import com.example.nudge.persistence.WebhookDelivery;

/** Retention-only bulk operations; called independently so no managed aggregates can become stale. */
public interface RetentionRepository extends Repository<Notification, NotificationId> {
    @Modifying
    @Query("delete from OutboxEntry o where o.status = 'PUBLISHED' and o.publishedAt < :before")
    void deletePublishedOutbox(OffsetDateTime before);

    @Modifying
    @Query("delete from IdempotencyKey k where k.expiresAt < :before")
    void deleteExpiredIdempotency(OffsetDateTime before);

    @Modifying
    @Query("delete from InboxEvent e where e.processedAt < :before")
    void deleteProcessedInbox(OffsetDateTime before);

    @Modifying
    @Query("delete from WebhookDelivery d where d.status <> 'PENDING' and d.createdAt < :before")
    void deleteCompletedWebhooks(OffsetDateTime before);

    @Modifying
    @Query("delete from Attempt a where a.createdAt < :before")
    void deleteOldAttempts(OffsetDateTime before);
}
