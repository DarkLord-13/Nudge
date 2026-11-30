package com.example.nudge.auth;

import com.example.nudge.NudgeApplication;
import com.example.nudge.common.BacklogMetrics;
import com.example.nudge.common.DeliveryMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.example.nudge.admin.AdminService;
import com.example.nudge.callback.CallbackInboxService;
import com.example.nudge.callback.CallbackProcessor;
import com.example.nudge.common.ApiException;
import com.example.nudge.notification.AcceptService;
import com.example.nudge.notification.Janitor;
import com.example.nudge.notification.NotificationService;
import com.example.nudge.notification.NotificationStatus;
import com.example.nudge.outbox.OutboxPublisher;
import com.example.nudge.persistence.AttemptRepository;
import com.example.nudge.persistence.IdempotencyKey;
import com.example.nudge.persistence.IdempotencyKeyRepository;
import com.example.nudge.persistence.InboxEventRepository;
import com.example.nudge.persistence.NotificationPartitionMaintenance;
import com.example.nudge.persistence.NotificationRepository;
import com.example.nudge.persistence.OutboxRepository;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.persistence.UsageCounterRepository;
import com.example.nudge.persistence.WebhookDeliveryRepository;
import com.example.nudge.security.CryptoService;
import com.example.nudge.template.TemplateRenderer;
import com.example.nudge.template.TemplateService;
import com.example.nudge.webhook.WebhookEventService;
import com.example.nudge.webhook.WebhookService;
import com.example.nudge.worker.NotificationDeliveryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import com.example.nudge.provider.ProviderGateway;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.example.nudge.admin.AdminService.CreateTenantRequest;
import com.example.nudge.admin.AdminService.SuppressionRequest;
import com.example.nudge.outbox.OutboxPublisher.MessagePayload;
import com.example.nudge.notification.CreateNotificationRequest;
import com.example.nudge.notification.Channel;
import com.example.nudge.template.TemplateService.CreateTemplateRequest;
import com.example.nudge.template.TemplateService.SetLiveRequest;
import com.example.nudge.webhook.WebhookService.CreateWebhookRequest;
import com.example.nudge.auth.TenantContext;
import com.example.nudge.auth.ApiKeyService;

/**
 * Exercises the actual Flyway schema and PostgreSQL locking semantics, not an in-memory SQL approximation.
 * All provider traffic uses a local stub; tests never send real notifications.
 */
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "notify.senders.email=nudge@example.com"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = NudgePersistenceTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class NudgePersistenceTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired AdminService admin;
    @Autowired ApiKeyService keys;
    @Autowired TemplateService templates;
    @Autowired AcceptService acceptance;
    @Autowired NotificationService notificationService;
    @Autowired NotificationDeliveryService delivery;
    @Autowired CallbackInboxService callbackInbox;
    @Autowired CallbackProcessor callbacks;
    @Autowired Janitor janitor;
    @Autowired NotificationPartitionMaintenance partitionMaintenance;
    @Autowired WebhookService webhooks;
    @Autowired NotificationRepository notifications;
    @Autowired AttemptRepository attempts;
    @Autowired OutboxRepository outbox;
    @Autowired InboxEventRepository inbox;
    @Autowired UsageCounterRepository usage;
    @Autowired WebhookDeliveryRepository webhookDeliveries;
    @Autowired IdempotencyKeyRepository idempotency;
    @Autowired TenantRepository tenants;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired StubProvider provider;
    @Autowired BacklogMetrics backlogMetrics;
    @Autowired MeterRegistry metrics;
    private UUID tenantId;

    @BeforeEach
    void setup() {
        jdbc.execute("truncate tenants, attempts, outbox, inbox_events, usage_counters cascade");
        jdbc.update("update plans set monthly_quota = 1000 where id = 'STARTER'");
        provider.outcome = new ProviderGateway.Accepted("provider-1");
        provider.requests.clear();
        tenantId = (UUID) admin.createTenant(new CreateTenantRequest("Integration", "STARTER")).get("id");
        TenantContext.set(tenantId);
        templates.create(new CreateTemplateRequest("welcome", "EMAIL", false,
                "Hi {{name}}", "Hello {{name}}", "<p>Hello {{name}}</p>"));
        templates.publish("welcome", 1, true);
    }

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void replayIsStableAndDifferentBodyConflictsWithoutConsumingQuota() {
        var first = acceptance.accept("same", request("person@example.com"));
        assertThat(acceptance.accept("same", request("person@example.com"))).isEqualTo(first);
        assertThatThrownBy(() -> acceptance.accept("same", request("different@example.com")))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("IDEMPOTENCY_CONFLICT"));
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(outbox.count()).isEqualTo(1);
        assertThat(usage.totalUsed(tenantId, java.time.YearMonth.now(java.time.ZoneOffset.UTC).toString())).isEqualTo(1);
    }

    @Test
    void partitionMaintenanceCreatesUtcMonthsAheadAndIsIdempotent() {
        partitionMaintenance.maintainPartitions();
        double createdAfterFirstRun = metrics.get("nudge.partition.maintenance.created").counter().count();
        var currentMonthStart = java.util.Objects.requireNonNull(jdbc.queryForObject(
                "select date_trunc('month', clock_timestamp() at time zone 'UTC')::date",
                java.time.LocalDate.class));
        var currentMonth = java.time.YearMonth.from(currentMonthStart);

        for (int offset = 0; offset <= 3; offset++) {
            String partition = "notifications_" + currentMonth.plusMonths(offset).toString().replace("-", "_");
            Boolean attached = jdbc.queryForObject(
                    """
                    select exists (
                      select 1 from pg_inherits inheritance
                      join pg_class child on child.oid = inheritance.inhrelid
                      where child.relname = ?
                    )
                    """,
                    Boolean.class, partition);
            assertThat(attached).isTrue();
        }

        partitionMaintenance.maintainPartitions();
        assertThat(metrics.get("nudge.partition.maintenance.created").counter().count())
                .isEqualTo(createdAfterFirstRun);
    }

    @Test
    void simultaneousReplaysCreateOneNotification() throws Exception {
        var ids = concurrently(4, () -> acceptance.accept("concurrent", request("person@example.com")).id());
        assertThat(ids).containsOnly(ids.getFirst());
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void simultaneousRequestsCannotExceedTheMonthlyQuota() throws Exception {
        jdbc.update("update plans set monthly_quota = 1 where id = 'STARTER'");
        var results = concurrently(4, () -> {
            try {
                acceptance.accept(UUID.randomUUID().toString(), request("person@example.com"));
                return "ACCEPTED";
            } catch (ApiException exception) {
                return exception.code();
            }
        });
        assertThat(results.stream().filter("ACCEPTED"::equals).count()).isEqualTo(1);
        assertThat(results.stream().filter("QUOTA_EXCEEDED"::equals).count()).isEqualTo(3);
        assertThat(notifications.count()).isEqualTo(1);
        assertThat(outbox.count()).isEqualTo(1);
    }

    @Test
    void simultaneousKeyCreationCannotExceedPlanLimit() throws Exception {
        var results = concurrently(4, () -> {
            try {
                keys.create(tenantId);
                return "CREATED";
            } catch (ApiException exception) {
                return exception.code();
            }
        });
        assertThat(results.stream().filter("CREATED"::equals).count()).isEqualTo(3);
        assertThat(results.stream().filter("KEY_LIMIT_REACHED"::equals).count()).isEqualTo(1);
    }

    @Test
    void cancellationIsTenantScopedAndCancelsOutbox() {
        String id = acceptance.accept("cancel", request("person@example.com")).id();
        UUID stranger = (UUID) admin.createTenant(new CreateTenantRequest("Stranger", "STARTER")).get("id");
        TenantContext.set(stranger);
        assertThatThrownBy(() -> notificationService.cancel(id))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("NOT_FOUND"));
        TenantContext.set(tenantId);
        assertThat(notificationService.cancel(id)).containsEntry("status_reason", "CANCELLED");
        assertThat(outbox.existsByNotificationIdAndStatus(id, "NEW")).isFalse();
        assertThat(notificationService.status(id).finalStatus()).isTrue();
        assertThat(notifications.findByIdValue(id).orElseThrow().getContentEnc()).isNull();
    }

    @Test
    void deliveryAndCallbacksAreMonotonicAndTransactional() throws Exception {
        var endpoint = webhooks.create(new CreateWebhookRequest("https://example.com/events",
                List.of("notification.sent", "notification.delivered")));
        String id = acceptance.accept("send", request("person@example.com")).id();
        var notification = notifications.findByIdValue(id).orElseThrow();
        var payload = new MessagePayload(id, notification.getCreatedAt(), tenantId.toString(), "NORMAL");
        delivery.process(payload);
        delivery.process(payload);
        assertThat(provider.requests).hasSize(1);
        assertThat(provider.requests.getFirst().text()).isEqualTo("Hello Nudge");
        assertThat(notificationService.status(id).status()).isEqualTo(NotificationStatus.SENT);
        assertThat(attempts.findByNotificationIdOrderByAttemptNo(id)).hasSize(1);
        var event = mapper.readTree("""
                {"sg_event_id":"delivered-1","event":"delivered","sg_message_id":"provider-1.extra",
                 "custom_args":{"notification_id":"%s","attempt_no":"1"}}
                """.formatted(id));
        callbackInbox.store("sendgrid", Map.of("delivered-1", event));
        callbackInbox.store("sendgrid", Map.of("delivered-1", event));
        assertThat(inbox.count()).isEqualTo(1);
        callbacks.processBatch();
        assertThat(notificationService.status(id).status()).isEqualTo(NotificationStatus.DELIVERED);
        callbackInbox.store("sendgrid", Map.of("late-1", mapper.readTree(event.toString().replace("delivered", "processed"))));
        callbacks.processBatch();
        assertThat(notificationService.status(id).status()).isEqualTo(NotificationStatus.DELIVERED);
        assertThat(webhookDeliveries.count()).isEqualTo(2);
        var dueWebhooks = new TransactionTemplate(transactionManager).execute(status -> webhookDeliveries.reserveDue());
        assertThat(dueWebhooks).hasSize(1).allSatisfy(item -> {
                    assertThat(item.getEndpointId()).isEqualTo(endpoint.id());
                    assertThat(mapper.readTree(item.getPayload()).path("notification_id").asText()).isEqualTo(id);
                });
        var json = mapper.valueToTree(notificationService.status(id));
        assertThat(json.has("recipient_masked")).isTrue();
        assertThat(json.path("final").asBoolean()).isTrue();
        assertThat(json.path("template").path("version").asInt()).isEqualTo(1);
        assertThat(json.path("attempts").get(0).has("attempt_no")).isTrue();
    }

    @Test
    void deferredSendsRefundAttemptBudgetAndUnknownOutcomesAreNeverResent() {
        provider.outcome = new ProviderGateway.Deferred("PROVIDER_NOT_CONFIGURED");
        String id = acceptance.accept("defer", request("person@example.com")).id();
        var notification = notifications.findByIdValue(id).orElseThrow();
        var payload = new MessagePayload(id, notification.getCreatedAt(), tenantId.toString(), "NORMAL");
        delivery.process(payload);
        var deferred = notifications.findByIdValue(id).orElseThrow();
        assertThat(deferred.getAttempts()).isZero();
        assertThat(deferred.getDeferrals()).isEqualTo(1);
        provider.outcome = new ProviderGateway.Unknown("TIMEOUT");
        delivery.process(payload);
        assertThat(notifications.findByIdValue(id).orElseThrow().getStatus()).isEqualTo(NotificationStatus.SENDING);
        delivery.process(payload);
        assertThat(provider.requests).hasSize(2);
        janitor.run();
        assertThat(notifications.findByIdValue(id).orElseThrow().getStatus()).isEqualTo(NotificationStatus.SENDING);
        jdbc.update("update notifications set stuck_after = now() - interval '1 second' where id = ?", id);
        janitor.run();
        delivery.process(payload);
        var unresolved = notifications.findByIdValue(id).orElseThrow();
        assertThat(unresolved.getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(unresolved.getStatusReason()).isEqualTo("PROVIDER_OUTCOME_UNKNOWN");
        assertThat(attempts.findByNotificationIdAndAttemptNo(id, 2).orElseThrow().getStatus()).isEqualTo("ABANDONED");
        assertThat(provider.requests).hasSize(2);
    }

    @Test
    void topLevelSendGridCallbackSettlesAnUncertainAttemptWithoutResending() throws Exception {
        provider.outcome = new ProviderGateway.Unknown("TIMEOUT");
        String id = acceptance.accept("reconcile", request("person@example.com")).id();
        var notification = notifications.findByIdValue(id).orElseThrow();
        var payload = new MessagePayload(id, notification.getCreatedAt(), tenantId.toString(), "NORMAL");
        delivery.process(payload);
        var event = mapper.readTree("""
                {"event":"delivered","sg_message_id":"provider-2.extra","notification_id":"%s","attempt_no":"1"}
                """.formatted(id));
        callbackInbox.store("sendgrid", Map.of("reconciled-1", event));
        callbacks.processBatch();
        janitor.run();
        delivery.process(payload);
        assertThat(notificationService.status(id).status()).isEqualTo(NotificationStatus.DELIVERED);
        assertThat(provider.requests).hasSize(1);
    }

    @Test
    void outboxReservationsAreExclusiveAndPublishedRowsAreNotReservedAgain() {
        String id = acceptance.accept("outbox", request("person@example.com")).id();
        jdbc.update("update outbox set next_attempt_at = now() - interval '45 seconds' where notification_id = ?", id);
        backlogMetrics.sample();
        assertThat(metrics.get("nudge.outbox.oldest.ready").tag("priority", "NORMAL").gauge().value())
                .isGreaterThanOrEqualTo(45);
        var tx = new TransactionTemplate(transactionManager);
        var reserved = tx.execute(status -> outbox.reserveReady(10));
        assertThat(reserved).hasSize(1);
        assertThat(reserved.getFirst().getNotificationId()).isEqualTo(id);
        var secondReservation = tx.execute(status -> outbox.reserveReady(10));
        assertThat(secondReservation).isEmpty();
        tx.executeWithoutResult(status -> outbox.markPublished(reserved.getFirst().getId(), tenants.currentTime()));
        var publishedReservation = tx.execute(status -> outbox.reserveReady(10));
        assertThat(publishedReservation).isEmpty();
    }

    @Test
    void migrationCommandRunsAgainstPostgresWithoutStartingRuntimeComponents() {
        NudgeApplication.main(new String[]{"migrate",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.default-schema=migration_smoke"});
        assertThat(jdbc.queryForObject(
                "select count(*) from migration_smoke.flyway_schema_history where success", Long.class))
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void outboxPublishFailuresBackOffAndStopAfterTenAttempts() {
        String id = acceptance.accept("publish-failure", request("person@example.com")).id();
        var tx = new TransactionTemplate(transactionManager);
        var reserved = tx.execute(status -> outbox.reserveReady(1));
        long rowId = reserved.getFirst().getId();
        for (int i = 0; i < 10; i++) {
            tx.executeWithoutResult(status -> outbox.recordPublishFailure(rowId));
        }
        assertThat(outbox.existsByNotificationIdAndStatus(id, "FAILED")).isTrue();
        assertThat(outbox.existsByNotificationIdAndStatus(id, "NEW")).isFalse();
    }

    @Test
    void janitorRecoversExpiredClaimsAndEmitsFinalFailuresOnlyOnce() {
        webhooks.create(new CreateWebhookRequest("https://example.com/events", List.of("notification.failed")));
        String id = acceptance.accept("recover", request("person@example.com")).id();
        var tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> notifications.lockByValue(id).orElseThrow()
                .claim(tenants.currentTime(), java.time.Duration.ofSeconds(60)));
        jdbc.update("update notifications set stuck_after = now() - interval '1 second' where id = ?", id);
        janitor.run();
        var recovered = notifications.findByIdValue(id).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(NotificationStatus.QUEUED);
        assertThat(recovered.getAttempts()).isZero();
        jdbc.update("""
                update notifications set stuck_after = now() - interval '1 second',
                  give_up_at = now() - interval '1 second' where id = ?
                """, id);
        janitor.run();
        janitor.run();
        assertThat(notifications.findByIdValue(id).orElseThrow().getStatus()).isEqualTo(NotificationStatus.FAILED);
        assertThat(webhookDeliveries.count()).isEqualTo(1);
    }

    @Test
    void keysHonorLimitsAndRevocation() {
        var first = keys.create(tenantId);
        keys.create(tenantId);
        keys.create(tenantId);
        assertThat(keys.authenticate(first.key())).isPresent();
        assertThatThrownBy(() -> keys.create(tenantId)).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("KEY_LIMIT_REACHED"));
        keys.revoke(tenantId, first.id());
        assertThat(keys.authenticate(first.key())).isEmpty();
        assertThat(keys.create(tenantId)).isNotNull();
    }

    @Test
    void publishedVersionsAreCopiedAndLiveSwitchIsExplicit() {
        assertThat(templates.addVersion("welcome").version()).isEqualTo(2);
        templates.publish("welcome", 2, false);
        assertThat(templates.setLive("welcome", new SetLiveRequest(2)).version()).isEqualTo(2);
        assertThatThrownBy(() -> templates.publish("welcome", 2, true)).isInstanceOf(ApiException.class);
    }

    @Test
    void suppressionUsesTheSameNormalizationAsAcceptance() {
        admin.addSuppression(new SuppressionRequest(tenantId, "EMAIL", " PERSON@Example.COM "));
        assertThatThrownBy(() -> acceptance.accept("suppressed", request("person@example.com")))
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo("RECIPIENT_SUPPRESSED"));
        assertThat(notifications.count()).isZero();
        assertThat(outbox.count()).isZero();
    }

    @Test
    void expiredIdempotencyKeysCanBeReused() {
        var first = acceptance.accept("expired", request("person@example.com"));
        jdbc.update("update idempotency_keys set expires_at = now() - interval '1 second'");
        var second = acceptance.accept("expired", request("different@example.com"));
        assertThat(second.id()).isNotEqualTo(first.id());
        var stored = new TransactionTemplate(transactionManager)
                .execute(status -> idempotency.findById(new IdempotencyKey.Key(tenantId, "expired")).orElseThrow());
        assertThat(stored.getNotificationId()).isEqualTo(second.id());
    }

    private CreateNotificationRequest request(String recipient) {
        return new CreateNotificationRequest(Channel.EMAIL, recipient, null, "welcome", null,
                Map.of("name", "Nudge"), null);
    }

    private <T> List<T> concurrently(int count, Callable<T> action) throws Exception {
        try (var executor = Executors.newFixedThreadPool(count)) {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<java.util.concurrent.Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(executor.submit(() -> {
                    TenantContext.set(tenantId);
                    try {
                        ready.countDown();
                        if (!start.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Concurrent test did not start");
                        }
                        return action.call();
                    } finally {
                        TenantContext.clear();
                    }
                }));
            }
            assertThat(ready.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(15, java.util.concurrent.TimeUnit.SECONDS));
            }
            return results;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EntityScan(basePackageClasses = Tenant.class)
    @EnableJpaRepositories(basePackageClasses = TenantRepository.class)
    @Import({AdminService.class, ApiKeyService.class, TemplateService.class, TemplateRenderer.class,
            AcceptService.class, NotificationService.class, NotificationDeliveryService.class,
            WebhookService.class, WebhookEventService.class, CallbackInboxService.class,
            NotificationPartitionMaintenance.class,
            CallbackProcessor.class, Janitor.class, DeliveryMetrics.class, BacklogMetrics.class})
    static class Config {
        @Bean
        ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }

        @Bean
        CryptoService cryptoService() {
            return new CryptoService(1, Base64.getEncoder().encodeToString(new byte[32]),
                    "integration-test-only-hmac-secret-32");
        }

        @Bean
        StubProvider provider() { return new StubProvider(); }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    static class StubProvider implements ProviderGateway {
        SendOutcome outcome;
        final List<SendRequest> requests = new ArrayList<>();

        @Override
        public SendOutcome send(SendRequest request) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            requests.add(request);
            return outcome;
        }
    }
}
