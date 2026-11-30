package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** Verified sender metadata; credentials remain in external configuration. */
@Entity
@Table(name = "sender_identities")
public class SenderIdentity {
    @Id
    private UUID id;
    private UUID tenantId;
    private String channel;
    private String value;
    private String status;

    protected SenderIdentity() {
    }

    public UUID getId() { return id; }
    public String getValue() { return value; }
    public boolean isVerifiedFor(UUID tenant) {
        return tenantId.equals(tenant) && "VERIFIED".equals(status);
    }
}
