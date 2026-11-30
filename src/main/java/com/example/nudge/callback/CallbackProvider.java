package com.example.nudge.callback;

import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public enum CallbackProvider {
    TWILIO("twilio"),
    SENDGRID("sendgrid");

    private final String pathName;

    CallbackProvider(String pathName) {
        this.pathName = pathName;
    }

    public String pathName() {
        return pathName;
    }

    public static CallbackProvider fromPath(String provider) {
        if (provider != null) {
            String normalized = provider.toLowerCase(Locale.ROOT);
            for (CallbackProvider value : values()) {
                if (value.pathName.equals(normalized)) {
                    return value;
                }
            }
        }

        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
