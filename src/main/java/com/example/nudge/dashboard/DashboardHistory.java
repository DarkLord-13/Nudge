package com.example.nudge.dashboard;

import com.example.nudge.common.ApiException;
import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.notification.Priority;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.TemplateRepository;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Tenant-scoped dashboard queries; the history list never exposes encrypted or full recipient data. */
@Service
class DashboardHistory {
    private static final int PAGE_SIZE = 25;
    private final NotificationRepository notifications;
    private final TemplateRepository templates;

    DashboardHistory(NotificationRepository notifications, TemplateRepository templates) {
        this.notifications = notifications;
        this.templates = templates;
    }

    /** Keyset pagination stays stable when newer notifications arrive between page requests. */
    @Transactional(readOnly = true)
    public HistoryPage history(UUID tenant, String cursor) {
        var limit = PageRequest.of(0, PAGE_SIZE + 1);
        var boundary = cursor == null ? null : Cursor.parse(cursor);
        var rows = boundary == null ? notifications.dashboardRecent(tenant, limit)
                : notifications.dashboardBefore(tenant, boundary.before(), boundary.id(), limit);
        var items = rows.stream().limit(PAGE_SIZE).map(n -> new MessageRow(n.getId(), n.getCreatedAt(),
                n.getChannel(), n.getRecipientMasked(), n.getPriority(), n.getStatus())).toList();
        var last = rows.size() > PAGE_SIZE ? items.getLast() : null;
        return new HistoryPage(items, last == null ? null : last.createdAt() + "/" + last.id());
    }

    @Transactional(readOnly = true)
    /** Exposes only live template names and channels needed to construct a safe test send. */
    public List<TemplateOption> liveTemplates(UUID tenant) {
        return templates.findByTenantIdAndLiveVersionIdIsNotNullOrderByName(tenant, PageRequest.of(0, 100))
                .stream().map(t -> new TemplateOption(t.getName(), t.getChannel())).toList();
    }

    record HistoryPage(List<MessageRow> items, String nextCursor) {}
    record MessageRow(String id, OffsetDateTime createdAt, String channel, String recipientMasked,
                      Priority priority, NotificationStatus status) {}
    record TemplateOption(String name, String channel) {}

    private record Cursor(OffsetDateTime before, String id) {
        /** Parses a timestamp and ULID cursor without accepting an unbounded query string. */
        static Cursor parse(String value) {
            if (value.length() <= 100) {
                var parts = value.split("/", -1);
                if (parts.length == 2 && parts[1].matches("[0-9A-HJKMNP-TV-Z]{26}")) {
                    try {
                        return new Cursor(OffsetDateTime.parse(parts[0]), parts[1]);
                    } catch (DateTimeParseException exception) {
                        throw invalidCursor();
                    }
                }
            }
            throw invalidCursor();
        }

        private static ApiException invalidCursor() {
            return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "Invalid notification cursor.");
        }
    }
}
