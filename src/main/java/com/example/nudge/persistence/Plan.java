package com.example.nudge.persistence;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;

import java.math.BigDecimal;
import java.util.Arrays;

/** Read-only subscription limits, provisioned through Flyway seed data. */
@Entity
@Table(name = "plans")
public class Plan {
    @Getter
    @Id
    private String id;

    @Getter
    private int ratePerMinute;

    @Getter
    private long monthlyQuota;

    private BigDecimal highPriorityShare;

    private String[] channels;

    @Getter
    private int maxActiveKeys;

    public boolean allows(String channel) { return Arrays.asList(channels).contains(channel); }

    public long highPriorityLimit() {
        return highPriorityShare.multiply(BigDecimal.valueOf(monthlyQuota)).longValue();
    }
}
