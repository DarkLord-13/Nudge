package com.example.nudge.dashboard;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.template.TemplateService;
import com.example.nudge.template.TemplateService.CreateTemplateRequest;
import com.example.nudge.template.TemplateService.DraftContent;
import com.example.nudge.template.TemplateService.PublishRequest;
import com.example.nudge.template.TemplateService.SetLiveRequest;
import java.security.Principal;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/app/api/templates")
class DashboardTemplateController {
    private final DashboardAccounts accounts;
    private final TemplateService templates;

    DashboardTemplateController(DashboardAccounts accounts, TemplateService templates) {
        this.accounts = accounts;
        this.templates = templates;
    }

    @GetMapping
    List<TemplateService.TemplateSummary> list(Principal principal) {
        return forTenant(principal, templates::list);
    }

    @GetMapping("/{name}")
    TemplateService.TemplateDetails detail(Principal principal, @PathVariable String name) {
        return forTenant(principal, () -> templates.detail(name));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    TemplateService.TemplateCreated create(Principal principal, @RequestBody CreateTemplateRequest request) {
        return forTenant(principal, () -> templates.create(request));
    }

    @PostMapping("/{name}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    TemplateService.TemplateCreated addVersion(Principal principal, @PathVariable String name) {
        return forTenant(principal, () -> templates.addVersion(name));
    }

    @PutMapping("/{name}/versions/{version}")
    TemplateService.TemplateCreated saveDraft(Principal principal, @PathVariable String name,
                                               @PathVariable int version, @RequestBody DraftContent content) {
        return forTenant(principal, () -> templates.saveDraft(name, version, content));
    }

    @PostMapping("/{name}/versions/{version}/publish")
    TemplateService.TemplateCreated publish(Principal principal, @PathVariable String name,
                                             @PathVariable int version,
                                             @RequestBody(required = false) PublishRequest request) {
        return forTenant(principal,
                () -> templates.publish(name, version, request != null && request.live()));
    }

    @PutMapping("/{name}/live")
    TemplateService.TemplateCreated setLive(Principal principal, @PathVariable String name,
                                              @RequestBody SetLiveRequest request) {
        return forTenant(principal, () -> templates.setLive(name, request));
    }

    private <T> T forTenant(Principal principal, Supplier<T> action) {
        var tenant = accounts.requireTenant(principal.getName());
        return TenantContext.asTenant(tenant.getId(), action);
    }
}
