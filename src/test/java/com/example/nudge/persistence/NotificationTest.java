package com.example.nudge.persistence;

import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.notification.Priority;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.example.nudge.persistence.Notification;

class NotificationTest {
    private final OffsetDateTime now = OffsetDateTime.parse("2026-11-20T00:00:00Z");

    @Test
    void claimsAreExclusiveAndLateWorkersAreFenced() {
        Notification notification = notification();
        assertThat(notification.claim(now, Duration.ofMinutes(1))).isTrue();
        int originalClaim = notification.getClaims();
        assertThat(notification.claim(now, Duration.ofMinutes(1))).isFalse();
        notification.recoverExpiredClaim(now.plusMinutes(2));
        assertThat(notification.getAttempts()).isZero();
        assertThat(notification.claim(now.plusMinutes(2), Duration.ofMinutes(1))).isTrue();
        assertThat(notification.ownsClaim(originalClaim)).isFalse();
        assertThat(notification.startSending(originalClaim, now.plusMinutes(2))).isFalse();
    }

    @Test
    void expiredLeaseCannotStartSending() {
        Notification notification = notification();
        notification.claim(now, Duration.ofSeconds(60));
        assertThat(notification.startSending(1, now.plusSeconds(60))).isFalse();
    }

    @Test
    void finalStatesCannotRegressAndEraseContent() {
        Notification notification = notification();
        assertThat(notification.complete(NotificationStatus.DELIVERED, null, now)).isTrue();
        assertThat(notification.getContentEnc()).isNull();
        assertThat(notification.markSent(now.plusSeconds(1))).isFalse();
        assertThat(notification.complete(NotificationStatus.FAILED, "LATE_BOUNCE", now.plusSeconds(2))).isFalse();
        assertThat(notification.getStatus()).isEqualTo(NotificationStatus.DELIVERED);
        assertThatThrownBy(() -> notification.complete(NotificationStatus.SENT, null, now))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deferralPreservesClaimNumberButRefundsAttemptBudget() {
        Notification notification = notification();
        notification.claim(now, Duration.ofMinutes(1));
        notification.startSending(1, now);
        notification.defer(now, Duration.ofSeconds(30));
        assertThat(notification.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(notification.getClaims()).isEqualTo(1);
        assertThat(notification.getAttempts()).isZero();
        assertThat(notification.getDeferrals()).isEqualTo(1);
    }

    private Notification notification() {
        return new Notification("01M7A1CM654XMR6JMWVGQB1CRE", UUID.randomUUID(), "EMAIL", Priority.NORMAL,
                false, new byte[]{1}, new byte[]{2}, "p***@example.com", null, null, new byte[]{3}, "key", now);
    }
}
