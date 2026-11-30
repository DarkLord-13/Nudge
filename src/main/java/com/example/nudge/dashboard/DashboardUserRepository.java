package com.example.nudge.dashboard;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

interface DashboardUserRepository extends JpaRepository<DashboardUser, String> {
    @Transactional
    @Modifying
    @Query(value = "insert into dashboard_users (email, tenant_id, password_hash) values (:email, :tenant, :hash)",
            nativeQuery = true)
    void insert(String email, UUID tenant, String hash);
}
