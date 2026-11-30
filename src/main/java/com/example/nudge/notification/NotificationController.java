package com.example.nudge.notification;

import java.util.Map;

import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.example.nudge.notification.AcceptService.AcceptedNotification;
import com.example.nudge.notification.NotificationService.NotificationView;
import jakarta.validation.Valid;

/** Notification HTTP contract; persistence and state changes belong to application services. */
@RequiredArgsConstructor
@RestController
@RequestMapping("/v1/notifications")
public class NotificationController {
    private final AcceptService acceptance;
    private final NotificationService notifications;

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AcceptedNotification accept(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody @NotNull CreateNotificationRequest request) {
        return acceptance.accept(idempotencyKey, request);
    }

    @GetMapping("/{id}")
    public NotificationView status(@PathVariable String id) {
        return notifications.status(id);
    }

    @PostMapping("/{id}/cancel")
    public Map<String, String> cancel(@PathVariable String id) {
        return notifications.cancel(id);
    }
}
