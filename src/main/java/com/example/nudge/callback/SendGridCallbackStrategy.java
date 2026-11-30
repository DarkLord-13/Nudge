package com.example.nudge.callback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Slf4j
@Component
@RequiredArgsConstructor
public class SendGridCallbackStrategy implements CallbackStrategy {

    private final CallbackInboxService inbox;
    private final ObjectMapper objectMapper;

    @Value("${notify.sendgrid.event-public-key:}")
    private final String sendGridPublicKey;

    @Override
    public CallbackProvider provider() {
        return CallbackProvider.SENDGRID;
    }

    @Override
    public void process(byte[] rawBody, HttpServletRequest request,
                        Map<String, String> headers) throws GeneralSecurityException {

        String signature = header(headers, "X-Twilio-Email-Event-Webhook-Signature");
        String timestamp = header(headers, "X-Twilio-Email-Event-Webhook-Timestamp");
        if (signature == null || timestamp == null || sendGridPublicKey.isBlank()
                || !verifySendGrid(rawBody, timestamp, signature)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        JsonNode events;
        try {
            events = objectMapper.readTree(rawBody);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Callback JSON is invalid.");
        }
        if (events == null || !events.isArray()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        Map<String, JsonNode> rows = new LinkedHashMap<>();
        for (JsonNode event : events) {
            String eventId = event.path("sg_event_id").asText(null);
            if (eventId == null || eventId.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            rows.putIfAbsent(eventId, event);
        }

        inbox.store(provider().pathName(), rows);
    }

    private boolean verifySendGrid(byte[] body, String timestamp, String signature) {
        try {
            String encodedKey = sendGridPublicKey
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] keyBytes = Base64.getDecoder().decode(encodedKey);
            X509EncodedKeySpec keySpec = new X509EncodedKeySpec(keyBytes);
            var publicKey = KeyFactory.getInstance("EC").generatePublic(keySpec);
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(timestamp.getBytes(StandardCharsets.UTF_8));
            verifier.update(body);
            return verifier.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            log.error("SendGrid callback signature could not be verified: {}", exception.getClass().getSimpleName());
            return false;
        }
    }

    private String header(Map<String, String> headers, String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }
}
