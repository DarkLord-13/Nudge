package com.example.nudge.persistence;

import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Creates monthly notification partitions ahead of time on one API instance at a time. */
@Slf4j
@Component
@OnRole(RuntimeRole.API)
public class NotificationPartitionMaintenance {
    private static final int LOCK_NAMESPACE = 1314147655;
    private static final int LOCK_ID = 1346724161;
    private static final int MAX_MONTHS_AHEAD = 24;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final int monthsAhead;
    private final Counter failures;
    private final Counter createdPartitions;
    private final Counter lockSkips;
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong();

    public NotificationPartitionMaintenance(
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            MeterRegistry metrics,
            @Value("${notify.partitions.months-ahead:3}") int monthsAhead) {
        if (monthsAhead < 1 || monthsAhead > MAX_MONTHS_AHEAD) {
            throw new IllegalArgumentException("notify.partitions.months-ahead must be between 1 and 24");
        }
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.monthsAhead = monthsAhead;
        failures = Counter.builder("nudge.partition.maintenance.failures").register(metrics);
        createdPartitions = Counter.builder("nudge.partition.maintenance.created").register(metrics);
        lockSkips = Counter.builder("nudge.partition.maintenance.lock.skips").register(metrics);
        Gauge.builder("nudge.partition.maintenance.last.success.timestamp.seconds",
                        lastSuccessEpochSeconds, AtomicLong::get)
                .register(metrics);
    }

    @Scheduled(
            initialDelayString = "${notify.partitions.initial-delay:10000}",
            fixedDelayString = "${notify.partitions.interval:86400000}")
    public void maintainPartitions() {
        try {
            MaintenanceResult result = transactions.execute(status -> maintainInTransaction());
            if (result == null) {
                throw new IllegalStateException("Partition maintenance transaction returned no result");
            }
            if (!result.lockAcquired()) {
                lockSkips.increment();
                return;
            }
            createdPartitions.increment(result.createdCount());
            lastSuccessEpochSeconds.set(result.completedAtEpochSeconds());
            if (result.createdCount() > 0) {
                log.info("Created {} notification month partition(s) through {}",
                        result.createdCount(), result.lastMonth());
            }
        } catch (RuntimeException exception) {
            failures.increment();
            log.error("Notification partition maintenance failed; it will retry on the next scheduled run",
                    exception);
        }
    }

    private MaintenanceResult maintainInTransaction() {
        Boolean lockAcquired = jdbc.queryForObject(
                "select pg_try_advisory_xact_lock(?, ?)", Boolean.class, LOCK_NAMESPACE, LOCK_ID);
        if (!Boolean.TRUE.equals(lockAcquired)) {
            return new MaintenanceResult(false, 0, null, 0);
        }

        LocalDate currentMonthStart = jdbc.queryForObject(
                "select date_trunc('month', clock_timestamp() at time zone 'UTC')::date",
                LocalDate.class);
        if (currentMonthStart == null) {
            throw new IllegalStateException("Could not read the current UTC month from PostgreSQL");
        }

        int created = 0;
        YearMonth lastMonth = null;
        YearMonth currentMonth = YearMonth.from(currentMonthStart);
        for (int offset = 0; offset <= monthsAhead; offset++) {
            YearMonth month = currentMonth.plusMonths(offset);
            if (ensurePartition(month)) {
                created++;
            }
            lastMonth = month;
        }

        Long completedAt = jdbc.queryForObject(
                "select extract(epoch from clock_timestamp())::bigint", Long.class);
        if (completedAt == null) {
            throw new IllegalStateException("Could not read the maintenance completion time from PostgreSQL");
        }
        return new MaintenanceResult(true, created, lastMonth, completedAt);
    }

    private boolean ensurePartition(YearMonth month) {
        String partitionName = "notifications_" + month.toString().replace("-", "_");
        LocalDate startDate = month.atDay(1);
        LocalDate endDate = month.plusMonths(1).atDay(1);
        String existingBound = partitionBound(partitionName);
        if (existingBound != null) {
            if (hasUnexpectedBounds(existingBound, startDate, endDate)) {
                throw new IllegalStateException("Partition " + partitionName
                        + " exists with unexpected bounds: " + existingBound);
            }
            return false;
        }

        OffsetDateTime start = startDate.atStartOfDay().atOffset(ZoneOffset.UTC);
        OffsetDateTime end = endDate.atStartOfDay().atOffset(ZoneOffset.UTC);
        Boolean fallbackHasRows = jdbc.queryForObject(
                "select exists (select 1 from notifications_default where created_at >= ? and created_at < ?)",
                Boolean.class, start, end);
        if (Boolean.TRUE.equals(fallbackHasRows)) {
            throw new IllegalStateException("Cannot create " + partitionName
                    + ": notifications_default already contains rows for " + startDate + " through " + endDate
                    + "; move those rows into the new partition before retrying");
        }

        String lowerBound = startDate + " 00:00:00+00";
        String upperBound = endDate + " 00:00:00+00";
        jdbc.execute("create table if not exists " + partitionName
                + " partition of notifications for values from (timestamptz '"
                + lowerBound + "') to (timestamptz '" + upperBound + "')");

        String createdBound = partitionBound(partitionName);
        if (hasUnexpectedBounds(createdBound, startDate, endDate)) {
            throw new IllegalStateException("Partition " + partitionName
                    + " was not created with the expected month bounds: " + createdBound);
        }
        return true;
    }

    private String partitionBound(String partitionName) {
        return jdbc.query(
                """
                select pg_get_expr(child.relpartbound, child.oid)
                from pg_inherits inheritance
                join pg_class parent on parent.oid = inheritance.inhparent
                join pg_namespace parent_schema on parent_schema.oid = parent.relnamespace
                join pg_class child on child.oid = inheritance.inhrelid
                where parent_schema.nspname = current_schema()
                  and parent.relname = 'notifications'
                  and child.relname = ?
                """,
                resultSet -> resultSet.next() ? resultSet.getString(1) : null,
                partitionName);
    }

    private boolean hasUnexpectedBounds(String actualBound, LocalDate startDate, LocalDate endDate) {
        return actualBound == null
                || !actualBound.contains(startDate.toString())
                || !actualBound.contains(endDate.toString());
    }

    private record MaintenanceResult(boolean lockAcquired, int createdCount, YearMonth lastMonth,
                                     long completedAtEpochSeconds) {
    }
}
