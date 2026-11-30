package com.example.nudge.common;

import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/** Validates, normalizes, and masks recipient addresses. */
public final class Recipient {
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern E164 = Pattern.compile("^\\+[1-9]\\d{1,14}$");

    /** Returns the canonical address for a supported notification channel. */
    public static String normalize(String channel, String address) {
        if (channel == null || address == null || address.isBlank()) {
            throw invalid();
        }

        String normalized = address.trim();
        switch (channel.toUpperCase(Locale.ROOT)) {
            case "EMAIL" -> {
                normalized = normalized.toLowerCase(Locale.ROOT);
                if (!EMAIL.matcher(normalized).matches()) {
                    throw invalid();
                }
            }
            case "SMS" -> {
                if (!E164.matcher(normalized).matches()) {
                    throw invalid();
                }
            }
            default -> throw invalid();
        }

        return normalized;
    }

    /** Masks an address before it is returned in API responses. */
    public static String mask(String channel, String address) {
        if ("EMAIL".equalsIgnoreCase(channel)) {
            int at = address.indexOf('@');
            return address.substring(0, 1) + "***" + address.substring(at);
        }
        if ("SMS".equalsIgnoreCase(channel)) {
            return "***" + address.substring(Math.max(0, address.length() - 4));
        }
        throw invalid();
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RECIPIENT",
                "Recipient is invalid for the selected channel.");
    }
}
