package com.example.nudge.persistence;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.Suppression;

public interface SuppressionRepository extends JpaRepository<Suppression, Suppression.Key> {
    /** Atomic upsert avoids a check-then-insert race between simultaneous provider callbacks. */
    @Modifying
    @Query(value = """
            insert into suppressions (tenant_id, channel, recipient_hash, reason)
            values (:tenantId, :channel, :hash, :reason) on conflict do nothing
            """, nativeQuery = true)
    void addIfAbsent(UUID tenantId, String channel, byte[] hash, String reason);
}
