package com.example.nudge.worker;

import com.example.nudge.common.DeliveryMetrics;
import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import com.example.nudge.outbox.OutboxPublisher.MessagePayload;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.time.Instant;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** AMQP boundary: reject malformed payloads, acknowledge handled jobs, and requeue processing failures. */
@Slf4j
@RequiredArgsConstructor
@Component
@OnRole(RuntimeRole.WORKER)
public class NotificationProcessor {
    private final ObjectMapper objectMapper;
    private final NotificationDeliveryService notificationDeliveryService;
    private final DeliveryMetrics deliveryMetrics;

    @RabbitListener(queues = "notif.high", concurrency = "4", containerFactory = "manualAckListenerFactory")
    public void receiveHigh(Message message, Channel channel) throws IOException {
        receive(message, channel);
    }

    @RabbitListener(queues = "notif.normal", concurrency = "4", containerFactory = "manualAckListenerFactory")
    public void receiveNormal(Message message, Channel channel) throws IOException {
        receive(message, channel);
    }

    @RabbitListener(queues = "notif.low", concurrency = "2", containerFactory = "manualAckListenerFactory")
    public void receiveLow(Message message, Channel channel) throws IOException {
        receive(message, channel);
    }

    private void receive(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        MessagePayload payload;

        try {
            payload = objectMapper.readValue(message.getBody(), MessagePayload.class);
            if (payload == null || payload.notificationId() == null || payload.createdAt() == null
                    || payload.schemaVersion() != 1) {
                throw new IllegalArgumentException("Missing queue fields or unsupported schema");
            }
        } catch (JacksonException | IllegalArgumentException exception) {
            log.warn("Rejecting malformed notification queue message: {}", exception.getClass().getSimpleName());
            channel.basicReject(tag, false);
            return;
        }

        var published = message.getMessageProperties().getTimestamp();
        if (published != null && !Boolean.TRUE.equals(message.getMessageProperties().getRedelivered())) {
            deliveryMetrics.queueLag(published.toInstant(), Instant.now());
        }

        try {
            notificationDeliveryService.process(payload);
        } catch (RuntimeException exception) {
            log.error("Notification processing failed for {}", payload.notificationId(), exception);
            channel.basicNack(tag, false, true);
            return;
        }

        channel.basicAck(tag, false);
    }
}