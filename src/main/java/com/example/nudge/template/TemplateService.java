package com.example.nudge.template;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.Template;
import com.example.nudge.persistence.TemplateRepository;
import com.example.nudge.persistence.TemplateVersion;
import com.example.nudge.persistence.TemplateVersionRepository;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.template.TemplateService.CreateTemplateRequest;
import com.example.nudge.template.TemplateService.SetLiveRequest;
import com.example.nudge.template.TemplateService.TemplateCreated;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.nudge.persistence.Tenant;

/** Owns template invariants; per-template locks prevent duplicate version numbers and lost live pointers. */
@Service
@Transactional
public class TemplateService {
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z][A-Za-z0-9_]*)\\s*}}");
    private final TemplateRepository templates;
    private final TemplateVersionRepository versions;
    private final TenantRepository tenants;

    public TemplateService(TemplateRepository templates, TemplateVersionRepository versions, TenantRepository tenants) {
        this.templates = templates;
        this.versions = versions;
        this.tenants = tenants;
    }

    public TemplateCreated create(CreateTemplateRequest request) {
        validate(request);
        var tenantId = TenantContext.requireTenantId();
        tenants.lockById(tenantId).orElseThrow(() -> notFound("Tenant not found."));
        if (templates.findByTenantIdAndName(tenantId, request.name().trim()).isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "TEMPLATE_EXISTS", "Template name already exists.");
        }
        var template = templates.save(new Template(tenantId, request.name().trim(), request.channel(), request.sensitive()));
        versions.save(new TemplateVersion(template.getId(), 1, request.subject(), request.textBody(),
                request.htmlBody(), variables(request.textBody(), request.htmlBody(), request.subject())));
        return new TemplateCreated(template.getName(), 1, "DRAFT");
    }

    /** Copies the latest published content into a draft; published content is never edited in place. */
    public TemplateCreated addVersion(String name) {
        var template = lockTemplate(name);
        var latest = versions.findFirstByTemplateIdAndStatusOrderByVersionNoDesc(template.getId(), "PUBLISHED")
                .orElseThrow(() -> notFound("Template version not found."));
        int nextVersion = versions.latestVersion(template.getId()) + 1;
        versions.save(latest.copyAsDraft(nextVersion));
        return new TemplateCreated(name, nextVersion, "DRAFT");
    }

    public TemplateCreated publish(String name, int version, boolean live) {
        var template = lockTemplate(name);
        var draft = versions.findByTemplateIdAndVersionNo(template.getId(), version)
                .filter(TemplateVersion::isDraft).orElseThrow(() ->
                        new ApiException(HttpStatus.CONFLICT, "VERSION_NOT_DRAFT", "Only a draft version can be published."));
        draft.publish(tenants.currentTime());
        if (live) {
            template.makeLive(draft);
        }
        return new TemplateCreated(name, version, "PUBLISHED");
    }

    public TemplateCreated setLive(String name, SetLiveRequest request) {
        if (request == null || request.version() < 1) {
            throw invalid("Published version is required.");
        }
        var template = lockTemplate(name);
        var version = versions.findByTemplateIdAndVersionNo(template.getId(), request.version())
                .filter(TemplateVersion::isPublished).orElseThrow(() ->
                        new ApiException(HttpStatus.BAD_REQUEST, "TEMPLATE_NOT_FOUND", "Published template version not found."));
        template.makeLive(version);
        return new TemplateCreated(name, request.version(), "PUBLISHED");
    }

    private Template lockTemplate(String name) {
        return templates.lockByTenantAndName(TenantContext.requireTenantId(), name)
                .orElseThrow(() -> notFound("Template not found."));
    }

    private void validate(CreateTemplateRequest request) {
        if (request == null || request.name() == null || request.name().isBlank() || request.name().length() > 100
                || request.channel() == null || !List.of("EMAIL", "SMS").contains(request.channel())
                || request.textBody() == null || request.textBody().isBlank() || request.textBody().length() > 20_000
                || request.subject() != null && request.subject().length() > 1_000
                || request.htmlBody() != null && request.htmlBody().length() > 20_000) {
            throw invalid("Template fields are invalid.");
        }
    }

    private String[] variables(String... bodies) {
        var names = new TreeSet<String>();
        for (String body : bodies) {
            if (body != null) {
                VARIABLE.matcher(body).results().forEach(match -> names.add(match.group(1)));
            }
        }
        return names.toArray(String[]::new);
    }

    private ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    private ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "TEMPLATE_NOT_FOUND", message);
    }


    public record CreateTemplateRequest(String name, String channel, boolean sensitive, String subject,
                                        String textBody, String htmlBody) {
    }

    public record SetLiveRequest(int version) {
    }

    public record PublishRequest(boolean live) {
    }

    public record TemplateCreated(String name, int version, String status) {
    }

}
