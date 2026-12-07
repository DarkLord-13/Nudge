package com.example.nudge.persistence;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import org.springframework.data.domain.Pageable;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface TemplateRepository extends JpaRepository<Template, UUID> {
    Optional<Template> findByTenantIdAndName(UUID tenantId, String name);
    List<Template> findByTenantIdOrderByName(UUID tenantId);
    List<Template> findByTenantIdAndLiveVersionIdIsNotNullOrderByName(UUID tenantId, Pageable page);

    /** Serializes version allocation and publication for a single template. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Template t where t.tenantId = :tenantId and t.name = :name")
    Optional<Template> lockByTenantAndName(UUID tenantId, String name);
}
