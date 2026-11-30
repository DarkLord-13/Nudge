package com.example.nudge.outbox;

import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import com.example.nudge.persistence.NotificationId;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxEntry;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.TenantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Publishes durable queue intents with broker confirms; duplicate publication is safe by design. */
@Slf4j
@RequiredArgsConstructor
@Component
@OnRole(RuntimeRole.API)
public class OutboxPublisher {
    private final OutboxRepository outboxRepository;
    private final NotificationRepository notificationRepository;
    private final TenantRepository tenantRepository;
    private final TransactionTemplate transactionTemplate;
    private final RabbitTemplate rabbitTemplate;

    @Value("${notify.outbox.batch-size:200}")
    private final int batchSize;

    @Scheduled(fixedDelayString = "${notify.outbox.poll-interval:500}")
    public void publishReady() {
        // Reserve just before I/O; a large batch must not expire while earlier rows await confirms.
        for (int published = 0; published < batchSize; published++) {
            // Reserve a single row to avoid holding a transaction open while waiting for RabbitMQ confirms.
            List<OutboxEntry> rows = transactionTemplate.execute(status -> outboxRepository.reserveReady(1));
            if (rows == null) {
                throw new IllegalStateException("Outbox reservation returned no result");
            }
            if (rows.isEmpty()) {
                return;
            }

            publish(rows.getFirst());
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
        }
    }

    private void publish(OutboxEntry row) {
        try {
            var notification = notificationRepository.findById(new NotificationId(row.getNotificationId(), row.getNotificationCreatedAt()))
                    .orElseThrow(() -> new IllegalStateException("Outbox references a missing notification"));

            MessagePayload payload = new MessagePayload(notification.getId(), notification.getCreatedAt(),
                    notification.getTenantId().toString(), notification.getPriority().name());
            CorrelationData correlation = new CorrelationData(Long.toString(row.getId()));

            rabbitTemplate.convertAndSend(
                    RabbitConfiguration.EXCHANGE,
                    row.getPriority().toLowerCase(java.util.Locale.ROOT),
                    payload,
                    message -> {
                        message.getMessageProperties().setContentType("application/json");
                        message.getMessageProperties().setTimestamp(new Date());
                        message.getMessageProperties().setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
                        return message;
                    },
                    correlation
            );

            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (!confirm.isAck() || correlation.getReturned() != null) {
                throw new IllegalStateException("RabbitMQ did not confirm outbox message");
            }

            transactionTemplate.executeWithoutResult(
                    status -> outboxRepository.markPublished(
                            row.getId(),
                            tenantRepository.currentTime()
                    )
            );
        } catch (InterruptedException | ExecutionException | TimeoutException | RuntimeException exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            log.error("Outbox publish failed for row {}", row.getId(), exception);
            transactionTemplate.executeWithoutResult(
                    status -> outboxRepository.recordPublishFailure(
                            row.getId()
                    )
            );
        }
    }


    public record MessagePayload(String notificationId,
                                 java.time.OffsetDateTime createdAt,
                                 String tenantId,
                                 String priority,
                                 int schemaVersion) {

        public MessagePayload(String notificationId, java.time.OffsetDateTime createdAt, String tenantId, String priority) {
            this(notificationId, createdAt, tenantId, priority, 1);
        }
    }
}