package com.example.nudge.callback;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@RequiredArgsConstructor
@Component
public class TwilioCallbackStrategy implements CallbackStrategy {
    private final CallbackInboxService inbox;
    private final ObjectMapper objectMapper;

    @Value("${notify.twilio.auth-token:}")
    private final String twilioToken;

    @Value("${notify.public-base-url:}")
    private final String publicBaseUrl;

    @Override
    public CallbackProvider provider() {
        return CallbackProvider.TWILIO;
    }

    @Override
    public void process(byte[] rawBody, HttpServletRequest request,
                        Map<String, String> headers) throws GeneralSecurityException {

        String signature = header(headers, "X-Twilio-Signature");
        String body = new String(rawBody, StandardCharsets.UTF_8);
        MultiValueMap<String, String> params =
                UriComponentsBuilder.fromUriString("?" + body).build().getQueryParams();

        StringBuilder signed = new StringBuilder(externalUrl(request));
        params.keySet().stream().sorted().forEach(key ->
                signed.append(key).append(params.getFirst(key) == null ? "" : params.getFirst(key)));

        if (twilioToken.isBlank() || signature == null
                || !constantEquals(signature, hmacSha1(twilioToken, signed.toString()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        String sid = value(params, "MessageSid");
        String messageStatus = value(params, "MessageStatus");
        if (sid == null || messageStatus == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        Map<String, Object> event = new LinkedHashMap<>();
        params.forEach((key, values) ->
                event.put(key, values.isEmpty() ? "" : values.getFirst()));
        if (request.getParameter("nid") != null) {
            event.put("nid", request.getParameter("nid"));
        }
        if (request.getParameter("att") != null) {
            event.put("att", request.getParameter("att"));
        }

        String eventId = sid + ":" + messageStatus;
        inbox.store(provider().pathName(), Map.of(eventId, objectMapper.valueToTree(event)));
    }

    private String externalUrl(HttpServletRequest request) {
        String base = publicBaseUrl.isBlank()
                ? request.getRequestURL().toString()
                : publicBaseUrl.replaceAll("/+$", "") + request.getRequestURI();
        return request.getQueryString() == null
                ? base
                : base + "?" + request.getQueryString();
    }

    private String hmacSha1(String secret, String value) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(
                mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }

    private boolean constantEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private String header(Map<String, String> headers, String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    private String value(MultiValueMap<String, String> params, String name) {
        return params.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(entry -> entry.getValue().getFirst())
                .findFirst()
                .orElse(null);
    }
}
