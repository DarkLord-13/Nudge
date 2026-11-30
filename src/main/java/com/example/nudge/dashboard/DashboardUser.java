package com.example.nudge.dashboard;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** One dashboard credential. Tenancy is assigned at provisioning, never by the browser. */
@Entity
@Table(name = "dashboard_users")
class DashboardUser {
    @Id
    private String email;
    private UUID tenantId;
    private String passwordHash;

    protected DashboardUser() {
    }

    DashboardUser(String email, UUID tenantId, String passwordHash) {
        this.email = email;
        this.tenantId = tenantId;
        this.passwordHash = passwordHash;
    }

    UUID tenantId() {
        return tenantId;
    }

    String passwordHash() {
        return passwordHash;
    }
}
