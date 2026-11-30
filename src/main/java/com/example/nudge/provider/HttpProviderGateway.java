package com.example.nudge.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.netty.http.client.HttpClient;

/** Translates provider HTTP responses into explicit delivery outcomes; timeouts remain unknown, not failures. */
@Component
public class HttpProviderGateway implements ProviderGateway {
    private static final Logger log = LoggerFactory.getLogger(HttpProviderGateway.class);
    private final WebClient sendGrid;
    private final WebClient twilio;
    private final String sendGridKey;
    private final String twilioSid;
    private final String twilioToken;
    private final String smsFrom;
    private final String publicBaseUrl;
    private final ObjectMapper objectMapper;

    public HttpProviderGateway(
            ObjectMapper objectMapper,
            @Value("${notify.sendgrid.base-url:https://api.sendgrid.com}") String sendGridUrl,
            @Value("${notify.sendgrid.api-key:}") String sendGridKey,
            @Value("${notify.twilio.base-url:https://api.twilio.com}") String twilioUrl,
            @Value("${notify.twilio.account-sid:}") String twilioSid,
            @Value("${notify.twilio.auth-token:}") String twilioToken,
            @Value("${notify.senders.sms:}") String smsFrom,
            @Value("${notify.public-base-url:}") String publicBaseUrl) {
        var connector = new ReactorClientHttpConnector(HttpClient.create().disableRetry(true));
        this.sendGrid = WebClient.builder().clientConnector(connector).baseUrl(sendGridUrl).build();
        this.objectMapper = objectMapper;
        this.twilio = WebClient.builder().clientConnector(connector).baseUrl(twilioUrl).build();
        this.sendGridKey = sendGridKey;
        this.twilioSid = twilioSid;
        this.twilioToken = twilioToken;
        this.smsFrom = smsFrom;
        this.publicBaseUrl = publicBaseUrl.replaceAll("/+$", "");
    }

    @Override
    public SendOutcome send(SendRequest request) {
        if ("EMAIL".equals(request.channel())) {
            return sendEmail(request);
        }
        if ("SMS".equals(request.channel())) {
            return sendSms(request);
        }
        return new Rejected("UNSUPPORTED_CHANNEL", "Channel is not supported.", false);
    }

    private SendOutcome sendEmail(SendRequest request) {
        if (sendGridKey.isBlank()) {
            return new Deferred("PROVIDER_NOT_CONFIGURED");
        }
        if (request.from() == null || request.from().isBlank()) {
            return new Deferred("SENDER_NOT_CONFIGURED");
        }
        Map<String, Object> personalization = new LinkedHashMap<>();
        personalization.put("to", List.of(Map.of("email", request.to())));
        personalization.put("custom_args", Map.of(
                "notification_id", request.notificationId(), "attempt_no", Integer.toString(request.attemptNo())));
        List<Map<String, String>> contents = new ArrayList<>();
        contents.add(Map.of("type", "text/plain", "value", request.text()));
        if (request.html() != null && !request.html().isBlank()) {
            contents.add(Map.of("type", "text/html", "value", request.html()));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("personalizations", List.of(personalization));
        payload.put("from", Map.of("email", request.from()));
        payload.put("subject", request.subject() == null ? "" : request.subject());
        payload.put("content", contents);
        try {
            ProviderResponse response = sendGrid.post().uri("/v3/mail/send")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + sendGridKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(payload)
                    .exchangeToMono(result -> result.bodyToMono(String.class).defaultIfEmpty("")
                            .map(body -> new ProviderResponse(result.statusCode().value(),
                                    result.headers().asHttpHeaders().getFirst("X-Message-Id"), body,
                                    result.headers().asHttpHeaders().getFirst("Retry-After"))))
                    .timeout(Duration.ofSeconds(8)).block();
            return mapResponse(response);
        } catch (RuntimeException exception) {
            log.warn("SendGrid outcome unknown for notification {} attempt {} ({})",
                    request.notificationId(), request.attemptNo(), exception.getClass().getSimpleName());
            return new Unknown(exception.getClass().getSimpleName());
        }
    }

    private SendOutcome sendSms(SendRequest request) {
        if (twilioSid.isBlank() || twilioToken.isBlank()) {
            return new Deferred("PROVIDER_NOT_CONFIGURED");
        }
        String from = request.from() == null || request.from().isBlank() ? smsFrom : request.from();
        if (from.isBlank()) {
            return new Deferred("SENDER_NOT_CONFIGURED");
        }
        LinkedMultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("To", request.to());
        form.add("From", from);
        form.add("Body", request.text());
        if (!publicBaseUrl.isBlank()) {
            form.add("StatusCallback", publicBaseUrl + "/v1/provider-callbacks/twilio?nid="
                    + request.notificationId() + "&att=" + request.attemptNo());
        }
        try {
            String accountPath = "/2010-04-01/Accounts/" + twilioSid + "/Messages.json";
            ProviderResponse response = twilio.post().uri(accountPath)
                    .headers(headers -> headers.setBasicAuth(twilioSid, twilioToken))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(BodyInserters.fromFormData(form))
                    .exchangeToMono(result -> result.bodyToMono(String.class).defaultIfEmpty("")
                            .map(body -> new ProviderResponse(result.statusCode().value(),
                                    extractJsonString(body, "sid"), body,
                                    result.headers().asHttpHeaders().getFirst("Retry-After"))))
                    .timeout(Duration.ofSeconds(8)).block();
            return mapResponse(response);
        } catch (RuntimeException exception) {
            log.warn("Twilio outcome unknown for notification {} attempt {} ({})",
                    request.notificationId(), request.attemptNo(), exception.getClass().getSimpleName());
            return new Unknown(exception.getClass().getSimpleName());
        }
    }

    private SendOutcome mapResponse(ProviderResponse response) {
        if (response == null) {
            return new Unknown("EMPTY_PROVIDER_RESPONSE");
        }
        if (response.status() >= 200 && response.status() < 300) {
            String providerId = response.providerMessageId();
            return providerId == null || providerId.isBlank()
                    ? new Unknown("MISSING_PROVIDER_MESSAGE_ID") : new Accepted(providerId);
        }
        if (response.status() == 401 || response.status() == 403) {
            return new Rejected("PROVIDER_AUTH", "HTTP " + response.status(), true);
        }
        if (response.status() == 429) {
            long seconds = parseRetryAfter(response.retryAfter());
            return new Throttled(Duration.ofSeconds(seconds));
        }
        if (response.status() == 400 || response.status() == 422) {
            return new Rejected("INVALID_RECIPIENT", "HTTP " + response.status(), false);
        }
        if (response.status() >= 500) {
            return new Unknown("PROVIDER_5XX");
        }
        return new Rejected("PROVIDER_REJECTED", "HTTP " + response.status(), false);
    }

    private long parseRetryAfter(String value) {
        if (value == null) {
            return 60;
        }
        try {
            return Math.max(1, Math.min(3600, Long.parseLong(value)));
        } catch (NumberFormatException exception) {
            return 60;
        }
    }

    private String extractJsonString(String json, String field) {
        if (json == null) {
            return null;
        }
        try {
            return objectMapper.readTree(json).path(field).asText(null);
        } catch (JsonProcessingException exception) {
            log.warn("Provider returned invalid JSON; message ID cannot be determined");
            return null;
        }
    }

    private record ProviderResponse(int status, String providerMessageId, String body, String retryAfter) {
    }
}
