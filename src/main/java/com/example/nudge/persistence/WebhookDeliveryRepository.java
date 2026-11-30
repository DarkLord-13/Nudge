package com.example.nudge.persistence;

import java.time.OffsetDateTime;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.WebhookDelivery;

public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, UUID> {
    @Query(value = """
            select min(d.next_try_at) from webhook_deliveries d
            join webhook_endpoints e on e.id = d.endpoint_id
            where d.status = 'PENDING' and e.status = 'ACTIVE' and d.next_try_at <= :now
            """, nativeQuery = true)
    Optional<Instant> oldestDueAt(OffsetDateTime now);

    /** Short database reservation; HTTP calls happen after this transaction commits. */
    @Query(value = """
            update webhook_deliveries set next_try_at = now() + interval '30 seconds'
            where id in (
              select d.id from webhook_deliveries d join webhook_endpoints e on e.id = d.endpoint_id
              where d.status = 'PENDING' and d.next_try_at <= now() and e.status = 'ACTIVE'
              order by d.next_try_at limit 1 for update of d skip locked
            ) returning *
            """, nativeQuery = true)
    List<WebhookDelivery> reserveDue();

    @Modifying
    @Query("""
            update WebhookDelivery d set d.status = 'DELIVERED', d.tries = d.tries + 1, d.lastError = null
            where d.id = :id and d.status = 'PENDING'
            """)
    void markDelivered(UUID id);

    @Modifying
    @Query("""
            update WebhookDelivery d set d.status = :status, d.tries = :tries,
              d.lastError = :error, d.nextTryAt = :nextTry
            where d.id = :id and d.status = 'PENDING'
            """)
    void recordFailure(UUID id, String status, int tries, String error, OffsetDateTime nextTry);
}
