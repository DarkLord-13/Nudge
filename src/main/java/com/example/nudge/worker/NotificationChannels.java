package com.example.nudge.worker;

import lombok.Getter;

@Getter
public enum NotificationChannels {
    EMAIL("EMAIL"),
    SMS("SMS");

    private final String channel;

    NotificationChannels(String channel) {
        this.channel = channel;
    }
}
