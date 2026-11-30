package com.example.nudge.persistence;

import com.example.nudge.notification.Priority;
import com.example.nudge.notification.NotificationStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.domain.Pageable;
import com.example.nudge.persistence.Notification;
import com.example.nudge.persistence.NotificationId;

public interface NotificationRepository extends JpaRepository<Notification, NotificationId> {
    Optional<Notification> findByIdValue(String value);
    Optional<Notification> findByIdValueAndTenantId(String value, UUID tenantId);

    @Query("""
            select n from Notification n where n.tenantId = :tenant
            order by n.id.createdAt desc, n.id.value desc
            """)
    List<Notification> dashboardRecent(UUID tenant, Pageable page);

    @Query("""
            select n from Notification n where n.tenantId = :tenant and
            (n.id.createdAt < :before or (n.id.createdAt = :before and n.id.value < :beforeId))
            order by n.id.createdAt desc, n.id.value desc
            """)
    List<Notification> dashboardBefore(UUID tenant, OffsetDateTime before, String beforeId, Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from Notification n where n.id = :id")
    Optional<Notification> lockByKey(NotificationId id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from Notification n where n.id.value = :value")
    Optional<Notification> lockByValue(String value);

    @Query("""
            select count(n) from Notification n
            where n.tenantId = :tenantId and n.id.createdAt >= :since and n.priority = :priority
            """)
    long countByPrioritySince(UUID tenantId, Priority priority, OffsetDateTime since);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select n from Notification n where n.status = :status and n.stuckAfter < :now order by n.stuckAfter")
    List<Notification> lockStuck(NotificationStatus status, OffsetDateTime now, Pageable page);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
            select n from Notification n where n.finalAt is not null and n.contentEnc is not null
            and (n.sensitive = true or n.finalAt < :before)
            """)
    List<Notification> lockContentForErasure(OffsetDateTime before, Pageable page);
}
