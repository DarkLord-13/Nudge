package com.example.nudge.dashboard;

import com.example.nudge.auth.TenantContext;
import com.example.nudge.notification.AcceptService;
import com.example.nudge.notification.CreateNotificationRequest;
import com.example.nudge.notification.NotificationService;
import jakarta.validation.Valid;
import java.security.Principal;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Exposes the same-origin dashboard and reuses existing notification behavior under session identity. */
@RestController
@RequestMapping("/app/api")
class DashboardController {
    private final DashboardAccounts accounts;
    private final DashboardHistory history;
    private final AcceptService acceptance;
    private final NotificationService notifications;

    DashboardController(DashboardAccounts accounts, DashboardHistory history, AcceptService acceptance,
                        NotificationService notifications) {
        this.accounts = accounts;
        this.history = history;
        this.acceptance = acceptance;
        this.notifications = notifications;
    }

    @GetMapping("/csrf")
    /** Returns the current session's CSRF header and token for same-origin browser writes. */
    CsrfView csrf(CsrfToken token) {
        return new CsrfView(token.getHeaderName(), token.getToken());
    }

    @GetMapping("/me")
    /** Reports the signed-in user and tenant without exposing tenant credentials. */
    SessionView me(Principal principal) {
        var tenant = accounts.requireTenant(principal.getName());
        return new SessionView(principal.getName(), tenant.getName());
    }

    @GetMapping("/messages")
    /** Lists notification metadata using stable, tenant-scoped keyset pagination. */
    DashboardHistory.HistoryPage messages(Principal principal, @RequestParam(required = false) String cursor) {
        return history.history(accounts.requireTenant(principal.getName()).getId(), cursor);
    }

    @GetMapping("/messages/{id}")
    /** Returns the existing public status view under the tenant resolved from the authenticated session. */
    NotificationService.NotificationView message(Principal principal, @PathVariable String id) {
        return TenantContext.asTenant(accounts.requireTenant(principal.getName()).getId(),
                () -> notifications.status(id));
    }

    @GetMapping("/templates/live")
    /** Lists the signed-in tenant's published templates for the test-send form. */
    List<DashboardHistory.TemplateOption> templates(Principal principal) {
        return history.liveTemplates(accounts.requireTenant(principal.getName()).getId());
    }

    @PostMapping("/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    /** Queues a notification through the public acceptance service and its existing idempotency contract. */
    AcceptService.AcceptedNotification send(Principal principal, @RequestHeader("Idempotency-Key") String key,
                                            @Valid @RequestBody CreateNotificationRequest request) {
        return TenantContext.asTenant(accounts.requireTenant(principal.getName()).getId(),
                () -> acceptance.accept(key, request));
    }

    record CsrfView(String headerName, String token) {}
    record SessionView(String email, String tenantName) {}
}
