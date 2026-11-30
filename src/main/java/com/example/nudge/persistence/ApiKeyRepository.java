package com.example.nudge.persistence;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.ApiKey;

public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {
    @EntityGraph(attributePaths = {"tenant", "tenant.plan"})
    Optional<ApiKey> findByKeyHash(byte[] keyHash);

    long countByTenantIdAndStatus(UUID tenantId, String status);

    Optional<ApiKey> findByIdAndTenantIdAndStatus(UUID id, UUID tenantId, String status);

    @Modifying
    @Query("update ApiKey k set k.lastUsedAt = :now where k.id = :id")
    void recordUse(UUID id, OffsetDateTime now);
}
