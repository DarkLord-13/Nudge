package com.example.nudge.persistence;

import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.OutboxEntry;

public interface OutboxRepository extends JpaRepository<OutboxEntry, Long> {
    @Query(value = """
            select min(next_attempt_at) from outbox
            where status = 'NEW' and priority = :priority and next_attempt_at <= :now
            """, nativeQuery = true)
    Optional<Instant> oldestReadyAt(String priority, OffsetDateTime now);

    boolean existsByNotificationIdAndStatus(String notificationId, String status);

    /**
     * Reserves a bounded batch across competing publishers without holding a transaction over AMQP.
     * Expired reservations may be republished: queue consumers must remain idempotent.
     */
    @Query(value = """
            update outbox set next_attempt_at = now() + interval '30 seconds'
            where id in (
              select id from outbox where status = 'NEW' and next_attempt_at <= now()
              order by case priority when 'HIGH' then 1 when 'NORMAL' then 2 else 3 end, id
              limit :batchSize for update skip locked
            ) returning *
            """, nativeQuery = true)
    List<OutboxEntry> reserveReady(int batchSize);

    @Modifying
    @Query("""
            update OutboxEntry o set o.status = 'PUBLISHED', o.publishedAt = :now
            where o.id = :id and o.status = 'NEW'
            """)
    void markPublished(long id, OffsetDateTime now);

    @Modifying
    @Query(value = """
            update outbox set publish_attempts = publish_attempts + 1,
              status = case when publish_attempts + 1 >= 10 then 'FAILED' else 'NEW' end,
              next_attempt_at = now() + make_interval(secs => least(power(2, publish_attempts + 1)::int, 60))
            where id = :id and status = 'NEW'
            """, nativeQuery = true)
    void recordPublishFailure(long id);

    @Modifying
    @Query("update OutboxEntry o set o.status = 'CANCELLED' where o.notificationId = :id and o.status = 'NEW'")
    void cancelPending(String id);
}
