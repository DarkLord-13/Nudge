package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

/** Accepted-message count; updates require the owning tenant's pessimistic lock. */
@Entity
@Table(name = "usage_counters")
public class UsageCounter {
    @EmbeddedId
    private Key id;

    private long sentCount;

    protected UsageCounter() {
    }

    public UsageCounter(UUID tenantId, String month, String channel) {
        id = new Key(tenantId, month, channel);
    }

    public void increment() { sentCount++; }

    @Embeddable
    public static class Key implements Serializable {
        private UUID tenantId;

        @Column(columnDefinition = "char(7)")
        @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
        private String month;

        private String channel;

        protected Key() {
        }

        public Key(UUID tenantId, String month, String channel) {
            this.tenantId = tenantId;
            this.month = month;
            this.channel = channel;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(tenantId, key.tenantId)
                    && Objects.equals(month, key.month) && Objects.equals(channel, key.channel);
        }

        @Override
        public int hashCode() { return Objects.hash(tenantId, month, channel); }
    }
}
