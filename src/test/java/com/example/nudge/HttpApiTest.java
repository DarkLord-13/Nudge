package com.example.nudge;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.assertThat;

/** Full application HTTP regression with isolated dependencies and disabled outbound delivery. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "notify.mode=test",
        "notify.admin.token=integration-admin-token",
        "notify.encryption.key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "notify.key-hmac-secret=integration-only-secret-at-least-32"
})
@Testcontainers
class HttpApiTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");
    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management");
    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.rabbitmq.addresses", RABBIT::getAmqpUrl);
        properties.add("spring.data.redis.url", () -> "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379));
    }

    @Autowired TestRestTemplate http;

    @Test
    void bootstrapsTenantPublishesTemplateAndAcceptsThenCancelsThroughHttp() {
        var tenant = post("/admin/tenants", "integration-admin-token",
                Map.of("name", "HTTP test", "planId", "STARTER"));
        assertThat(tenant.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String tenantId = tenant.getBody().path("id").asText();
        var key = post("/admin/tenants/" + tenantId + "/keys", "integration-admin-token", null);
        assertThat(key.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String apiKey = key.getBody().path("key").asText();
        assertThat(post("/v1/templates", apiKey, Map.of("name", "hello", "channel", "EMAIL",
                "textBody", "Hello Nudge")).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post("/v1/templates/hello/versions/1/publish", apiKey, Map.of("live", true))
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        HttpHeaders headers = headers(apiKey);
        headers.set("Idempotency-Key", "http-smoke");
        var request = new HttpEntity<>(Map.of("channel", "EMAIL", "to", "person@example.com", "template", "hello"), headers);
        var accepted = http.postForEntity("/v1/notifications", request, JsonNode.class);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(accepted.getBody().path("status").asText()).isEqualTo("QUEUED");
        assertThat(http.postForEntity("/v1/notifications", request, JsonNode.class).getBody())
                .isEqualTo(accepted.getBody());
        String id = accepted.getBody().path("id").asText();
        var status = http.exchange("/v1/notifications/" + id, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(status.getBody().path("recipient_masked").asText()).isEqualTo("p***@example.com");
        assertThat(status.getBody().path("final").asBoolean()).isFalse();
        assertThat(status.getHeaders().getFirst("X-Request-Id")).isNotBlank();
        assertThat(post("/v1/notifications/" + id + "/cancel", apiKey, null).getBody()
                .path("status_reason").asText()).isEqualTo("CANCELLED");
        var unauthenticated = http.getForEntity("/v1/notifications/" + id, JsonNode.class);
        assertThat(unauthenticated.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unauthenticated.getBody().path("error").path("code").asText()).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void dashboardUsesCsrfAndTenantScopedSessions() {
        String admin = "integration-admin-token";
        var tenant = post("/admin/tenants", admin, Map.of("name", "Dashboard tenant", "planId", "STARTER"));
        String tenantId = tenant.getBody().path("id").asText();
        String email = "dashboard@example.com";
        String password = "dashboard-test-only-password";
        String provision = "/admin/tenants/" + tenantId + "/dashboard-users";
        assertThat(post(provision, admin, Map.of("email", email, "password", password)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(post(provision, admin, Map.of("email", email, "password", password)).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(http.getForEntity("/app/api/me", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String key = post("/admin/tenants/" + tenantId + "/keys", admin, null).getBody().path("key").asText();
        assertThat(post("/v1/templates", key, Map.of("name", "hello", "channel", "EMAIL", "textBody", "Hello"))
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(post("/v1/templates/hello/versions/1/publish", key, Map.of("live", true)).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        String login = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password=" + password;
        var form = new HttpHeaders();
        form.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        assertThat(http.postForEntity("/app/api/login", new HttpEntity<>(login, form), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        var csrf = http.getForEntity("/app/api/csrf", JsonNode.class);
        form.set(HttpHeaders.COOKIE, sessionCookie(csrf));
        form.set(csrf.getBody().path("headerName").asText(), csrf.getBody().path("token").asText());
        var signedIn = http.postForEntity("/app/api/login", new HttpEntity<>(login, form), Void.class);
        assertThat(signedIn.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        String cookie = sessionCookie(signedIn);
        assertThat(cookie).isNotEqualTo(sessionCookie(csrf));

        var browser = new HttpHeaders();
        browser.set(HttpHeaders.COOKIE, cookie);
        assertThat(dashboardGet("/me", browser).getBody().path("tenantName").asText()).isEqualTo("Dashboard tenant");
        assertThat(dashboardGet("/templates", browser).getBody().get(0).path("name").asText()).isEqualTo("hello");
        var renewed = dashboardGet("/csrf", browser).getBody();
        browser.set(renewed.path("headerName").asText(), renewed.path("token").asText());
        browser.set("Idempotency-Key", "dashboard-smoke");
        browser.setContentType(MediaType.APPLICATION_JSON);
        var accepted = http.postForEntity("/app/api/messages",
                new HttpEntity<>(Map.of("channel", "EMAIL", "template", "hello", "to", "person@example.com"), browser),
                JsonNode.class);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String id = accepted.getBody().path("id").asText();
        var items = dashboardGet("/messages", browser).getBody().path("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).path("id").asText()).isEqualTo(id);
        assertThat(dashboardGet("/messages/" + id, browser).getBody().path("recipient_masked").asText())
                .isEqualTo("p***@example.com");

        var other = post("/admin/tenants", admin, Map.of("name", "Other tenant", "planId", "STARTER"));
        String otherId = other.getBody().path("id").asText();
        assertThat(post("/admin/tenants/" + otherId + "/dashboard-users", admin,
                Map.of("email", "other-dashboard@example.com", "password", password)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        var otherBrowser = new HttpHeaders();
        otherBrowser.set(HttpHeaders.COOKIE, dashboardLogin("other-dashboard@example.com", password));
        assertThat(dashboardGet("/messages", otherBrowser).getBody().path("items")).isEmpty();
        assertThat(dashboardGet("/messages/" + id, otherBrowser).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(http.postForEntity("/app/api/logout", new HttpEntity<>(browser), Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(dashboardGet("/messages", browser).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void dashboardLoginThrottleIsPerAccountBehindASharedProxy() {
        String admin = "integration-admin-token";
        var tenant = post("/admin/tenants", admin, Map.of("name", "Login limits", "planId", "STARTER"));
        String tenantId = tenant.getBody().path("id").asText();
        String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
        String throttledEmail = "throttled-" + suffix + "@example.com";
        String allowedEmail = "allowed-" + suffix + "@example.com";
        String password = "dashboard-test-only-password";
        for (String email : java.util.List.of(throttledEmail, allowedEmail)) {
            assertThat(post("/admin/tenants/" + tenantId + "/dashboard-users", admin,
                    Map.of("email", email, "password", password)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }

        var csrf = http.getForEntity("/app/api/csrf", JsonNode.class);
        String cookie = sessionCookie(csrf);
        String csrfHeader = csrf.getBody().path("headerName").asText();
        String csrfToken = csrf.getBody().path("token").asText();
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set(csrfHeader, csrfToken);

        String invalidPassword = "incorrect-password";
        String invalidForm = "email=" + URLEncoder.encode(throttledEmail, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(invalidPassword, StandardCharsets.UTF_8);
        for (int attempt = 0; attempt < 10; attempt++) {
            assertThat(http.postForEntity("/app/api/login", new HttpEntity<>(invalidForm, headers), Void.class)
                    .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(http.postForEntity("/app/api/login", new HttpEntity<>(invalidForm, headers), Void.class)
                .getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        assertThat(dashboardLogin(allowedEmail, password)).startsWith("NUDGE_SESSION=");
    }

    private ResponseEntity<JsonNode> dashboardGet(String path, HttpHeaders browser) {
        return http.exchange("/app/api" + path, HttpMethod.GET, new HttpEntity<>(browser), JsonNode.class);
    }

    private String dashboardLogin(String email, String password) {
        var csrf = http.getForEntity("/app/api/csrf", JsonNode.class);
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        headers.set(HttpHeaders.COOKIE, sessionCookie(csrf));
        headers.set(csrf.getBody().path("headerName").asText(), csrf.getBody().path("token").asText());
        String form = "email=" + URLEncoder.encode(email, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        var response = http.postForEntity("/app/api/login", new HttpEntity<>(form, headers), Void.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        return sessionCookie(response);
    }

    private String sessionCookie(ResponseEntity<?> response) {
        return response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE).stream()
                .filter(value -> value.startsWith("NUDGE_SESSION=") && !value.contains("Max-Age=0"))
                .map(value -> value.split(";", 2)[0]).findFirst().orElseThrow();
    }

    private ResponseEntity<JsonNode> post(String path, String token, Object body) {
        return http.postForEntity(path, new HttpEntity<>(body, headers(token)), JsonNode.class);
    }

    private HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
