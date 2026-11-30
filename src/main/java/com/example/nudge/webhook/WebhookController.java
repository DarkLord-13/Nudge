package com.example.nudge.webhook;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.example.nudge.webhook.WebhookService.CreateWebhookRequest;
import com.example.nudge.webhook.WebhookService.CreatedWebhook;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.webhook.WebhookService;

/** Tenant webhook subscription API. Signing secrets are returned only on creation. */
@RestController
@RequestMapping("/v1/webhooks")
public class WebhookController {
    private final WebhookService service;

    public WebhookController(WebhookService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedWebhook create(@RequestBody CreateWebhookRequest request) {
        return service.create(request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disable(@PathVariable UUID id) {
        service.disable(id);
    }
}
