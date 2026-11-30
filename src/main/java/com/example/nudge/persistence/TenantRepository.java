package com.example.nudge.persistence;

import jakarta.persistence.LockModeType;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.Tenant;

public interface TenantRepository extends JpaRepository<Tenant, UUID> {
    /** Serializes key issuance and quota admission, including first-use rows that do not exist yet. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Tenant t where t.id = :id")
    Optional<Tenant> lockById(UUID id);

    /** Uses the database clock so separate API and worker machines agree on lease boundaries. */
    @Query(value = "select current_timestamp", nativeQuery = true)
    java.time.Instant currentInstant();

    default OffsetDateTime currentTime() {
        return currentInstant().atOffset(java.time.ZoneOffset.UTC);
    }
}
