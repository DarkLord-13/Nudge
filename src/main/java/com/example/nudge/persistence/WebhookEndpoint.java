package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.Arrays;
import java.util.UUID;

/** Tenant webhook subscription; its signing secret is encrypted at rest. */
@Entity
@Table(name = "webhook_endpoints")
public class WebhookEndpoint {
    @Id
    private UUID id;
    private UUID tenantId;
    private String url;
    private byte[] signingSecretEnc;
    private String[] events;
    private String status;

    protected WebhookEndpoint() {
    }

    public WebhookEndpoint(UUID tenantId, String url, byte[] secret, String[] events) {
        id = UUID.randomUUID();
        this.tenantId = tenantId;
        this.url = url;
        signingSecretEnc = secret;
        this.events = events.clone();
        status = "ACTIVE";
    }

    public UUID getId() { return id; }
    public String getUrl() { return url; }
    public byte[] getSigningSecretEnc() { return signingSecretEnc; }
    public boolean subscribesTo(String event) { return Arrays.asList(events).contains(event); }
    public void disable() { status = "DISABLED"; }
}
