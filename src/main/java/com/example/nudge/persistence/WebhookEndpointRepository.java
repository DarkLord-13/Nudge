package com.example.nudge.persistence;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import com.example.nudge.persistence.WebhookEndpoint;

public interface WebhookEndpointRepository extends JpaRepository<WebhookEndpoint, UUID> {
    List<WebhookEndpoint> findByTenantIdAndStatus(UUID tenantId, String status);
    Optional<WebhookEndpoint> findByIdAndTenantIdAndStatus(UUID id, UUID tenantId, String status);
}
