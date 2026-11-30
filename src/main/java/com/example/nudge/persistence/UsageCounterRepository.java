package com.example.nudge.persistence;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import com.example.nudge.persistence.UsageCounter;

public interface UsageCounterRepository extends JpaRepository<UsageCounter, UsageCounter.Key> {
    @Query("""
            select coalesce(sum(u.sentCount), 0) from UsageCounter u
            where u.id.tenantId = :tenantId and u.id.month = :month
            """)
    long totalUsed(UUID tenantId, String month);
}
