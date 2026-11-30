package com.example.nudge.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import com.example.nudge.persistence.SenderIdentity;

public interface SenderIdentityRepository extends JpaRepository<SenderIdentity, UUID> {
    Optional<SenderIdentity> findByTenantIdAndChannelAndValueAndStatus(
            UUID tenantId, String channel, String value, String status);
}
