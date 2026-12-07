package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Immutable message content after publication, also enforced by a PostgreSQL trigger. */
@Entity
@Table(name = "template_versions")
public class TemplateVersion {
    @Id
    private UUID id;
    private UUID templateId;
    private int versionNo;
    private String subject;
    private String textBody;
    private String htmlBody;
    private String[] variables;
    private String status;
    private OffsetDateTime publishedAt;

    protected TemplateVersion() {
    }

    public TemplateVersion(UUID templateId, int versionNo, String subject, String textBody,
                           String htmlBody, String[] variables) {
        id = UUID.randomUUID();
        this.templateId = templateId;
        this.versionNo = versionNo;
        this.subject = subject;
        this.textBody = textBody;
        this.htmlBody = htmlBody;
        this.variables = variables.clone();
        status = "DRAFT";
    }

    public UUID getId() { return id; }
    public UUID getTemplateId() { return templateId; }
    public int getVersionNo() { return versionNo; }
    public String getSubject() { return subject; }
    public String getTextBody() { return textBody; }
    public String getHtmlBody() { return htmlBody; }
    public String[] getVariables() { return variables.clone(); }
    public boolean isPublished() { return "PUBLISHED".equals(status); }
    public boolean isDraft() { return "DRAFT".equals(status); }

    public void updateDraft(String subject, String textBody, String htmlBody, String[] variables) {
        if (!isDraft()) {
            throw new IllegalStateException("Published template versions are immutable");
        }
        this.subject = subject;
        this.textBody = textBody;
        this.htmlBody = htmlBody;
        this.variables = variables.clone();
    }

    public void publish(OffsetDateTime now) {
        if (!isDraft()) {
            throw new IllegalStateException("Only draft versions can be published");
        }
        status = "PUBLISHED";
        publishedAt = now;
    }

    public TemplateVersion copyAsDraft(int nextVersion) {
        return new TemplateVersion(templateId, nextVersion, subject, textBody, htmlBody, variables);
    }
}
