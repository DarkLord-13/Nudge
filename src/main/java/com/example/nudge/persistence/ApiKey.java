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

/** Stores only a digest and display prefix; the plaintext key is returned once at creation. */
@Entity
@Table(name = "api_keys")
public class ApiKey {
    @Getter
    @Id
    private UUID id;

    @Getter
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "tenant_id")
    private Tenant tenant;

    @Getter
    private byte[] keyHash;

    private String keyPrefix;
    private String status;
    private OffsetDateTime createdAt;
    private OffsetDateTime lastUsedAt;
    private OffsetDateTime revokedAt;

    protected ApiKey() {
    }

    public ApiKey(Tenant tenant, byte[] hash, String prefix, OffsetDateTime now) {
        id = UUID.randomUUID();
        this.tenant = tenant;
        keyHash = hash;
        keyPrefix = prefix;
        status = "ACTIVE";
        createdAt = now;
    }

    public boolean isActive() { return "ACTIVE".equals(status); }

    public void revoke(OffsetDateTime now) {
        status = "REVOKED";
        revokedAt = now;
    }
}
