package com.example.nudge.provider;

import java.time.Duration;

/** Provider boundary. Only a definite rejection permits immediate failure; unknown results wait for reconciliation. */
public interface ProviderGateway {
    /** Performs one bounded network attempt; must not run inside a database transaction. */
    SendOutcome send(SendRequest request);

    record SendRequest(String provider, String channel, String notificationId, int attemptNo, String to,
                       String from, String subject, String text, String html) {
    }

    sealed interface SendOutcome permits Accepted, Rejected, Throttled, Deferred, Unknown {
    }
    record Accepted(String providerMessageId) implements SendOutcome {
    }
    record Rejected(String errorCode, String detail, boolean authenticationFailure) implements SendOutcome {
    }
    record Throttled(Duration retryAfter) implements SendOutcome {
    }
    record Deferred(String reason) implements SendOutcome {
    }
    record Unknown(String reason) implements SendOutcome {
    }
}
