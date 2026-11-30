package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Tenant row also serves as the serialization lock for quotas and API-key limits. */
@Entity
@Table(name = "tenants")
public class Tenant {
    @Getter
    @Id
    private UUID id;

    @Getter
    private String name;

    @Getter
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "plan_id")
    private Plan plan;

    @Getter
    private String status;

    private OffsetDateTime createdAt;

    protected Tenant() {
    }

    public Tenant(String name, Plan plan, OffsetDateTime now) {
        this.id = UUID.randomUUID();
        this.name = name;
        this.plan = plan;
        this.status = "ACTIVE";
        this.createdAt = now;
    }

    public boolean isActive() { return "ACTIVE".equals(status); }
    public void suspend() { status = "SUSPENDED"; }
    public void resume() { status = "ACTIVE"; }
}
