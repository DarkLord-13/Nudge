package com.example.nudge.callback;

import jakarta.servlet.http.HttpServletRequest;
import java.security.GeneralSecurityException;
import java.util.Map;

public interface CallbackStrategy {
    CallbackProvider provider();

    void process(byte[] rawBody, HttpServletRequest request,
                 Map<String, String> headers) throws GeneralSecurityException;
}
