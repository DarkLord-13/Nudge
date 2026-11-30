package com.example.nudge.persistence;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.Attempt;

public interface AttemptRepository extends JpaRepository<Attempt, Long> {
    List<Attempt> findByNotificationIdOrderByAttemptNo(String notificationId);
    Optional<Attempt> findByNotificationIdAndAttemptNo(String notificationId, int attemptNo);
    @Query("""
            select a.notificationId as notificationId, a.attemptNo as attemptNo from Attempt a
            where a.provider = :provider and a.notificationId = :notificationId and a.attemptNo = :attemptNo
            """)
    Optional<Reference> correlate(String provider, String notificationId, int attemptNo);

    @Query("""
            select a.notificationId as notificationId, a.attemptNo as attemptNo from Attempt a
            where a.provider = :provider and a.providerMessageId = :providerMessageId
            """)
    Optional<Reference> correlateByProviderMessage(String provider, String providerMessageId);

    /** Projection avoids loading mutable attempt state before the notification lock is acquired. */
    interface Reference {
        String getNotificationId();
        int getAttemptNo();
    }
}
