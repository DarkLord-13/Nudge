package com.example.nudge.webhook;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.WebhookEndpoint;
import com.example.nudge.persistence.WebhookEndpointRepository;
import com.example.nudge.security.CryptoService;
import com.example.nudge.webhook.WebhookService.CreateWebhookRequest;
import com.example.nudge.webhook.WebhookService.CreatedWebhook;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Validates subscriptions and stores encrypted signing secrets; dispatch rechecks public DNS. */
@Service
@Transactional
public class WebhookService {
    private static final List<String> ALLOWED_EVENTS = List.of(
            "notification.sent", "notification.delivered", "notification.failed");
    private final WebhookEndpointRepository endpoints;
    private final CryptoService crypto;
    private final SecureRandom random = new SecureRandom();

    public WebhookService(WebhookEndpointRepository endpoints, CryptoService crypto) {
        this.endpoints = endpoints;
        this.crypto = crypto;
    }

    public CreatedWebhook create(CreateWebhookRequest request) {
        URI uri;
        try {
            uri = URI.create(request.url());
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw invalid("Webhook URL is invalid.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getPort() != -1 && uri.getPort() != 443) {
            throw invalid("Webhook URL must use HTTPS on the standard port.");
        }
        List<String> events = request.events() == null || request.events().isEmpty()
                ? List.of("notification.delivered", "notification.failed") : request.events();
        if (events.stream().anyMatch(event -> !ALLOWED_EVENTS.contains(event))) {
            throw invalid("Webhook events are invalid.");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String secret = "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var endpoint = endpoints.save(new WebhookEndpoint(TenantContext.requireTenantId(), uri.toString(),
                crypto.encrypt(secret), events.toArray(String[]::new)));
        return new CreatedWebhook(endpoint.getId(), uri.toString(), events, secret);
    }

    public void disable(UUID id) {
        var endpoint = endpoints.findByIdAndTenantIdAndStatus(id, TenantContext.requireTenantId(), "ACTIVE")
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Webhook endpoint not found."));
        endpoint.disable();
    }

    private ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }


    public record CreateWebhookRequest(String url, List<String> events) {
    }

    public record CreatedWebhook(UUID id, String url, List<String> events,
                                  @com.fasterxml.jackson.annotation.JsonProperty("signing_secret") String signingSecret) {
    }

}
