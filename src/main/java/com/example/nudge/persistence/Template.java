package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.UUID;

/** Named, tenant-owned template; its live pointer only references a published version. */
@Entity
@Table(name = "templates")
public class Template {
    @Id
    private UUID id;
    private UUID tenantId;
    private String name;
    private String channel;
    private boolean sensitive;
    private UUID liveVersionId;

    protected Template() {
    }

    public Template(UUID tenantId, String name, String channel, boolean sensitive) {
        id = UUID.randomUUID();
        this.tenantId = tenantId;
        this.name = name;
        this.channel = channel;
        this.sensitive = sensitive;
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public String getChannel() { return channel; }
    public boolean isSensitive() { return sensitive; }
    public UUID getLiveVersionId() { return liveVersionId; }

    public void makeLive(TemplateVersion version) {
        if (!id.equals(version.getTemplateId()) || !version.isPublished()) {
            throw new IllegalArgumentException("Live version must be published and belong to this template");
        }
        liveVersionId = version.getId();
    }
}
