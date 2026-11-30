package com.example.nudge.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.OffsetDateTime;
import java.util.Objects;

/** Both columns are required because PostgreSQL notifications are partitioned by creation time. */
@Getter
@AllArgsConstructor
@NoArgsConstructor
@Embeddable
public class NotificationId implements Serializable {
    @Column(name = "id", columnDefinition = "char(26)")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
    private String value;

    private OffsetDateTime createdAt;

    @Override
    public boolean equals(Object other) {
        return other instanceof NotificationId key && Objects.equals(value, key.value)
                && Objects.equals(createdAt, key.createdAt);
    }

    @Override
    public int hashCode() { return Objects.hash(value, createdAt); }
}