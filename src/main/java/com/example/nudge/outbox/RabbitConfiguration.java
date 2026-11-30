package com.example.nudge.outbox;

import com.example.nudge.common.RuntimeRole;
import com.example.nudge.common.RuntimeRole.OnRole;
import org.jetbrains.annotations.NotNull;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * Declares the RabbitMQ topology and worker listener settings for notification delivery.
 *
 * <p>Notifications are published to {@value #EXCHANGE} and routed by priority to one of the
 * durable quorum queues. Messages that are dead-lettered from those queues are routed through
 * {@value #DLX} to {@code notif.dlq}. This class declares the DLQ, but does not consume or
 * automatically reprocess messages from it.
 *
 * <p>The listener factory is created only in the worker runtime role; the exchanges and queues
 * are declared wherever this configuration is active.
 */
@Configuration
public class RabbitConfiguration {
    /** Direct exchange used to route notifications according to their priority. */
    public static final String EXCHANGE = "notif.direct";

    /** Fanout exchange that forwards dead-lettered messages to bound dead-letter queues. */
    public static final String DLX = "notif.dlx";

    /** Creates the durable exchange used by notification publishers. */
    @Bean
    DirectExchange notificationExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    /** Creates the durable exchange that broadcasts dead-lettered messages to its bound queues. */
    @Bean
    FanoutExchange deadLetterExchange() {
        return new FanoutExchange(DLX, true, false);
    }

    /** Creates the durable quorum queue for high-priority notifications. */
    @Bean
    Queue highQueue() {
        return notificationQueue("notif.high");
    }

    /** Creates the durable quorum queue for normal-priority notifications. */
    @Bean
    Queue normalQueue() {
        return notificationQueue("notif.normal");
    }

    /** Creates the durable quorum queue for low-priority notifications. */
    @Bean
    Queue lowQueue() {
        return notificationQueue("notif.low");
    }

    /**
     * Creates the durable quorum dead-letter queue.
     *
     * <p>Messages remain here until a consumer or operator handles them; this configuration
     * does not provide automatic DLQ reprocessing.
     */
    @Bean
    Queue deadLetterQueue() {
        return QueueBuilder.durable("notif.dlq").quorum().build();
    }

    /** Routes every message from the fanout dead-letter exchange to the dead-letter queue. */
    @Bean
    Binding deadLetterBinding(@Qualifier("deadLetterQueue") Queue deadLetterQueue, FanoutExchange deadLetterExchange) {
        return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange);
    }

    /** Routes messages with the {@code high} key to the high-priority queue. */
    @Bean
    Binding highBinding(DirectExchange notificationExchange, @Qualifier("highQueue") Queue highQueue) {
        return BindingBuilder.bind(highQueue).to(notificationExchange).with("high");
    }

    /** Routes messages with the {@code normal} key to the normal-priority queue. */
    @Bean
    Binding normalBinding(DirectExchange notificationExchange, @Qualifier("normalQueue") Queue normalQueue) {
        return BindingBuilder.bind(normalQueue).to(notificationExchange).with("normal");
    }

    /** Routes messages with the {@code low} key to the low-priority queue. */
    @Bean
    Binding lowBinding(DirectExchange notificationExchange, @Qualifier("lowQueue") Queue lowQueue) {
        return BindingBuilder.bind(lowQueue).to(notificationExchange).with("low");
    }

    /** Creates the Jackson converter used to encode and decode RabbitMQ message payloads as JSON. */
    @Bean
    Jackson2JsonMessageConverter rabbitMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     * Creates the listener-container factory used by worker-role RabbitMQ listeners.
     *
     * <p>Manual acknowledgement lets each listener ACK successfully processed messages or reject
     * and requeue failed deliveries. A prefetch of 20 allows up to 20 unacknowledged messages per
     * consumer, not a limit on the queue's backlog. On shutdown, the container is configured to
     * stop promptly and allow up to 20 seconds for shutdown handling.
     *
     * @param configurer applies Spring Boot's listener defaults
     * @param connectionFactory connection to the configured RabbitMQ broker
     * @param converter JSON message converter for listener payloads
     * @return configured listener-container factory
     */
    @Bean
    @OnRole(RuntimeRole.WORKER)
    SimpleRabbitListenerContainerFactory manualAckListenerFactory(
            @NotNull SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory,
            Jackson2JsonMessageConverter converter) {

        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setMessageConverter(converter);
        factory.setPrefetchCount(20);
        // Complete the current delivery and requeue prefetched work instead of draining the whole buffer.
        factory.setContainerCustomizer(
                container -> {
                    container.setForceStop(true);
                    container.setShutdownTimeout(20_000);
                });
        return factory;
    }

    /**
     * Creates a durable quorum notification queue that dead-letters messages after the broker's
     * configured delivery limit is reached.
     *
     * @param name queue name
     * @return configured notification queue
     */
    private Queue notificationQueue(String name) {
        return QueueBuilder
                .durable(name)
                .quorum()
                .deadLetterExchange(DLX)
                .withArgument("x-delivery-limit", 5)
                .build();
    }
}
