package com.example.nudge.provider;

import lombok.Getter;

@Getter
public enum Providers {
    SEND_GRID("sendgrid"),
    TWILIO("twilio");

    private final String provider;

    Providers(String provider) {
        this.provider = provider;
    }
}
