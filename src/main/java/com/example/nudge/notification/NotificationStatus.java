package com.example.nudge.notification;

/** Delivery states; SENT is provider acceptance, not proof of delivery. */
public enum NotificationStatus {
    QUEUED, CLAIMED, SENDING, SENT, DELIVERED, FAILED;

    public boolean isFinal() {
        return this == DELIVERED || this == FAILED;
    }
}
