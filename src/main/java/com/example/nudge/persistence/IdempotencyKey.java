package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;

import java.io.Serializable;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/** A 24-hour association between a tenant's request fingerprint and accepted notification. */
@Entity
@Table(name = "idempotency_keys")
public class IdempotencyKey {
    @EmbeddedId
    private Key id;

    @Getter
    @Column(columnDefinition = "char(26)")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
    private String notificationId;

    @Getter
    private byte[] requestHash;

    private OffsetDateTime expiresAt;

    protected IdempotencyKey() {
    }

    public IdempotencyKey(UUID tenant, String key, String notification, byte[] hash, OffsetDateTime now) {
        id = new Key(tenant, key);
        renew(notification, hash, now);
    }

    public boolean isExpired(OffsetDateTime now) { return !expiresAt.isAfter(now); }

    public void renew(String notification, byte[] hash, OffsetDateTime now) {
        notificationId = notification;
        requestHash = hash;
        expiresAt = now.plusHours(24);
    }

    @Embeddable
    public static class Key implements Serializable {
        private UUID tenantId;
        @Column(name = "idem_key")
        private String value;

        protected Key() {
        }

        public Key(UUID tenantId, String value) {
            this.tenantId = tenantId;
            this.value = value;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(tenantId, key.tenantId)
                    && Objects.equals(value, key.value);
        }

        @Override
        public int hashCode() { return Objects.hash(tenantId, value); }
    }
}
