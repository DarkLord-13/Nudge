package com.example.nudge.persistence;

import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/** Suppression lookup stores a keyed recipient digest, never a plaintext address. */
@Entity
@Table(name = "suppressions")
public class Suppression {
    @EmbeddedId
    private Key id;
    private String reason;

    protected Suppression() {
    }

    @Embeddable
    public static class Key implements Serializable {
        private UUID tenantId;
        private String channel;
        private byte[] recipientHash;

        protected Key() {
        }

        public Key(UUID tenantId, String channel, byte[] recipientHash) {
            this.tenantId = tenantId;
            this.channel = channel;
            this.recipientHash = recipientHash.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Objects.equals(tenantId, key.tenantId)
                    && Objects.equals(channel, key.channel) && Arrays.equals(recipientHash, key.recipientHash);
        }

        @Override
        public int hashCode() { return Objects.hash(tenantId, channel, Arrays.hashCode(recipientHash)); }
    }
}
