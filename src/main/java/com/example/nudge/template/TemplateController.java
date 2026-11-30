package com.example.nudge.template;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.example.nudge.template.TemplateService.CreateTemplateRequest;
import com.example.nudge.template.TemplateService.PublishRequest;
import com.example.nudge.template.TemplateService.SetLiveRequest;
import com.example.nudge.template.TemplateService.TemplateCreated;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.template.TemplateService;

/** Tenant-scoped template creation, versioning, and publication API. */
@RestController
@RequestMapping("/v1/templates")
public class TemplateController {
    private final TemplateService service;

    public TemplateController(TemplateService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateCreated create(@RequestBody CreateTemplateRequest request) {
        return service.create(request);
    }

    @PostMapping("/{name}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateCreated addVersion(@PathVariable String name) {
        return service.addVersion(name);
    }

    @PostMapping("/{name}/versions/{version}/publish")
    public TemplateCreated publish(@PathVariable String name, @PathVariable int version,
                                   @RequestBody(required = false) PublishRequest request) {
        return service.publish(name, version, request != null && request.live());
    }

    @PutMapping("/{name}/live")
    public TemplateCreated setLive(@PathVariable String name, @RequestBody SetLiveRequest request) {
        return service.setLive(name, request);
    }
}
