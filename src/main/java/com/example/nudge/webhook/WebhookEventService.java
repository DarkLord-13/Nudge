package com.example.nudge.webhook;

import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.persistence.WebhookDelivery;
import com.example.nudge.persistence.WebhookDeliveryRepository;
import com.example.nudge.persistence.WebhookEndpointRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.f4b6a3.ulid.UlidCreator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Appends client events in the caller's transaction: a rolled-back state change cannot emit a webhook. */
@Service
public class WebhookEventService {
    private final WebhookEndpointRepository endpoints;
    private final WebhookDeliveryRepository deliveries;
    private final TenantRepository tenants;
    private final ObjectMapper objectMapper;

    public WebhookEventService(WebhookEndpointRepository endpoints, WebhookDeliveryRepository deliveries,
                               TenantRepository tenants, ObjectMapper objectMapper) {
        this.endpoints = endpoints;
        this.deliveries = deliveries;
        this.tenants = tenants;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID tenantId, String notificationId, String status, String reason) {
        String eventType = "notification." + status.toLowerCase(Locale.ROOT);
        var now = tenants.currentTime();
        for (var endpoint : endpoints.findByTenantIdAndStatus(tenantId, "ACTIVE")) {
            if (!endpoint.subscribesTo(eventType)) {
                continue;
            }
            String eventId = "evt_" + UlidCreator.getUlid();
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_id", eventId);
            event.put("type", eventType);
            event.put("notification_id", notificationId);
            event.put("status", status);
            event.put("reason", reason);
            event.put("occurred_at", now.toString());
            try {
                deliveries.save(new WebhookDelivery(endpoint.getId(), eventId, notificationId,
                        objectMapper.writeValueAsString(event), now));
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Could not serialize client webhook event", exception);
            }
        }
    }
}
