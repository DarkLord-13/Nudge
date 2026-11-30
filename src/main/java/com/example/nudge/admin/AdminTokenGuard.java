package com.example.nudge.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Constant-time verification of the separately provisioned internal administration token. */
@Component
public class AdminTokenGuard {
    private final byte[] configuredToken;

    public AdminTokenGuard(@Value("${notify.admin.token:}") String configuredToken) {
        this.configuredToken = configuredToken.getBytes(StandardCharsets.UTF_8);
    }

    public void require(String authorization) {
        if (configuredToken.length == 0 || authorization == null || !authorization.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        byte[] supplied = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(configuredToken, supplied)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }
}
