package com.example.nudge.webhook;

import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import com.example.nudge.security.CryptoService;
import com.example.nudge.persistence.WebhookDeliveryRepository;
import com.example.nudge.persistence.WebhookEndpointRepository;
import com.example.nudge.persistence.TenantRepository;
import java.nio.charset.StandardCharsets;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;

/** Reserves webhook batches in short transactions and performs signed HTTP requests outside them. */
@Component
@OnRole(RuntimeRole.WORKER)
public class WebhookDispatcher {
    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final int[] RETRY_MINUTES = {1, 5, 30, 120, 360, 1440};
    private final WebhookDeliveryRepository deliveries;
    private final WebhookEndpointRepository endpoints;
    private final TenantRepository tenants;
    private final TransactionTemplate transactions;
    private final CryptoService crypto;
    private final WebClient client = WebClient.builder().build();

    public WebhookDispatcher(WebhookDeliveryRepository deliveries, WebhookEndpointRepository endpoints,
                             TenantRepository tenants, org.springframework.transaction.PlatformTransactionManager txManager,
                             CryptoService crypto) {
        this.deliveries = deliveries;
        this.endpoints = endpoints;
        this.tenants = tenants;
        this.transactions = new TransactionTemplate(txManager);
        this.crypto = crypto;
    }

    @Scheduled(fixedDelay = 1000)
    public void dispatchDue() {
        // Keep reservations fresh instead of leasing 100 rows before up to 500 seconds of HTTP I/O.
        for (int dispatched = 0; dispatched < 100 && !Thread.currentThread().isInterrupted(); dispatched++) {
            List<Delivery> batch = transactions.execute(status -> deliveries.reserveDue().stream().map(delivery -> {
                    var endpoint = endpoints.findById(delivery.getEndpointId())
                            .orElseThrow(() -> new IllegalStateException("Webhook endpoint is missing"));
                    return new Delivery(delivery.getId(), delivery.getEventId(), delivery.getPayload(), delivery.getTries(),
                            endpoint.getUrl(), endpoint.getSigningSecretEnc());
                }).toList());
            if (batch == null) {
                throw new IllegalStateException("Webhook reservation returned no result");
            }
            if (batch.isEmpty()) {
                return;
            }
            send(batch.getFirst());
        }
    }

    private void send(Delivery delivery) {
        try {
            WebhookUrlValidator.validate(delivery.url());
            String body = delivery.payload();
            String timestamp = Long.toString(OffsetDateTime.now(ZoneOffset.UTC).toEpochSecond());
            String signature = hmac(crypto.decrypt(delivery.secretEnc()), timestamp + "." + body);
            Integer statusCode = client.post().uri(delivery.url())
                    .header("X-Notify-Event-Id", delivery.eventId())
                    .header("X-Notify-Timestamp", timestamp)
                    .header("X-Notify-Signature", "sha256=" + signature)
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .exchangeToMono(response -> response.releaseBody().thenReturn(response.statusCode().value()))
                    .timeout(java.time.Duration.ofSeconds(5)).block();
            if (statusCode != null && statusCode >= 200 && statusCode < 300) {
                transactions.executeWithoutResult(status -> deliveries.markDelivered(delivery.id()));
            } else {
                retry(delivery, "HTTP_" + statusCode);
            }
        } catch (UnknownHostException | GeneralSecurityException | RuntimeException exception) {
            log.warn("Webhook delivery {} failed: {}", delivery.eventId(), exception.getClass().getSimpleName());
            retry(delivery, exception.getClass().getSimpleName());
        }
    }

    private void retry(Delivery delivery, String error) {
        int nextTry = delivery.tries() + 1;
        transactions.executeWithoutResult(status -> {
            var now = tenants.currentTime();
            boolean exhausted = nextTry > RETRY_MINUTES.length;
            deliveries.recordFailure(delivery.id(), exhausted ? "GAVE_UP" : "PENDING", nextTry, error,
                    exhausted ? now : now.plusMinutes(RETRY_MINUTES[nextTry - 1]));
        });
    }

    private String hmac(String secret, String value) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }

    private record Delivery(java.util.UUID id, String eventId, String payload, int tries,
                            String url, byte[] secretEnc) {
    }
}
