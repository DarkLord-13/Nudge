# Nudge Notification Service

**Nudge** is the application and product name. It is a multi-tenant notification service with an asynchronous Postgres outbox and RabbitMQ worker pipeline. The backend targets Java 21 and Spring Boot 3.3, uses the `com.example.nudge` Java package root, and keeps notification content encrypted at rest.

## Code structure and persistence

Controllers handle HTTP only; application services validate requests and own transactions. The `persistence` package contains JPA entities and Spring Data repositories. Entities are never serialized as API responses. Notification states and priority budgets are explicit types, and entity methods describe state transitions instead of scattering them through SQL.

| Package | Responsibility |
| --- | --- |
| `admin`, `auth` | Tenant lifecycle, digest-only API keys, request authentication |
| `template` | Version allocation, publication, variable validation and rendering |
| `notification` | Acceptance, quota admission, status, cancellation, recovery |
| `persistence` | Schema mappings, repositories, database locking and retention |
| `outbox`, `worker` | Confirmed queue publication, manual acknowledgement and delivery orchestration |
| `provider`, `callback` | Provider HTTP outcomes, signature verification, durable callback processing |
| `webhook` | Tenant subscriptions and signed, retried client events |
| `common`, `security`, `ratelimit` | Error envelopes, recipient normalization, encryption and rate limits |

The main flow is `NotificationController -> AcceptService -> repositories`, followed asynchronously by `OutboxPublisher -> RabbitMQ -> NotificationProcessor -> NotificationDeliveryService -> ProviderGateway`. Provider callbacks enter a deduplicated inbox; `CallbackProcessor` advances delivery state and creates client webhook events in the same transaction.

**Concurrency rules:** acceptance locks the tenant before checking idempotency and admitting quota, including across channels. API-key issuance uses that same lock for plan limits. Template updates lock the template before allocating a version. Delivery, callbacks, cancellation and recovery lock the notification row. A monotonically increasing claim number prevents stale workers from overwriting a newer attempt. Notification identity maps **both** `id` and `created_at`, preserving the existing partitioned primary key.

JPA does not eliminate the need for SQL. The few native queries are confined to repositories for atomic PostgreSQL `ON CONFLICT` inserts, `SKIP LOCKED` queue reservations, retry backoff, and the database clock. Normal CRUD and state transitions use JPA. Publishers reserve one row immediately before network I/O so a large batch cannot outlive its reservation while waiting behind earlier requests. No database transaction is held across provider, RabbitMQ, or webhook network calls.

**Schema ownership:** Flyway still owns the existing migrations, partitions, constraints and published-template trigger. Hibernate uses `ddl-auto=validate`, not `update`, and open-session-in-view is disabled. This refactor requires no database reset or changes to existing credentials. Rebuild the application images to deploy it; do not remove the Postgres volume.

Public types and non-obvious invariants have Javadoc. Start with `AcceptService`, `Notification`, `NotificationDeliveryService` and `CallbackProcessor` to understand delivery correctness.

## Production rollout and delivery operations

**Publish and host:** Push the source to GitHub without your local `.env` files. Push a version tag such as `v0.1.0` to build and publish `ghcr.io/<owner>/<repo>:v0.1.0` after CI passes. If the package is private, give the hosting platform read access. GitHub Pages cannot run the Spring API or Redis sessions: deploy the published image to a container host, which serves both the dashboard at `/app/` and its API from the same origin.

On the host, configure `NOTIFY_DB_URL`, `NOTIFY_DB_USER`, `NOTIFY_DB_PASSWORD`, `NOTIFY_REDIS_URL`, `NOTIFY_AMQP_URL` and the secrets listed in `.env.example`. For a small deployment, use `NOTIFY_MODE=all`, terminate HTTPS at the host's proxy, and set `SERVER_SERVLET_SESSION_COOKIE_SECURE=true` and `SPRING_FLYWAY_ENABLED=false` on the runtime service. Run the migration command with Flyway enabled first. Keep Postgres, Redis, RabbitMQ, and the admin endpoints off the public network.

- **Migration:** Run `java -jar app.jar migrate` against the target database from the release image, wait for exit code 0, then roll out the API and worker with `SPRING_FLYWAY_ENABLED=false`. Use backward-compatible expand/contract changes across releases. For a Compose rehearsal, build the image, wait for PostgreSQL to be healthy, then run `docker compose -f deploy\docker-compose.yml run --rm --no-deps -e SPRING_FLYWAY_ENABLED=true api-1 migrate`. Set `NUDGE_RUNTIME_FLYWAY_ENABLED=false` before starting the runtime services. Local Compose still defaults to startup migrations.
- **First rollout of the no-resend policy:** Stop the old API instances (their janitors can still requeue ambiguous sends) before starting the new API instances. Allow active consumers to drain during replacement. The API checks PostgreSQL, RabbitMQ and Redis readiness; the Compose worker checks PostgreSQL and RabbitMQ. Keep the management endpoint private.
- **Delivery contract:** `FAILED / PROVIDER_OUTCOME_UNKNOWN` means Nudge could not confirm the send, not that the recipient did not receive it. A verified callback can resolve the attempt before finalization. Check provider records and callback configuration before deliberately creating a new notification; an automatic replay could duplicate a delivery.
- **Monitoring:** Scrape `/actuator/prometheus` on both roles and load `deploy/prometheus/alerts.yml`. For outbox lag, check broker reachability and publisher confirms; for webhook lag, check worker health and endpoint responses. For unresolved outcomes, correlate notification and attempt IDs with the provider and check callback ingress before considering a replay.
- **Notification partitions:** API instances coordinate the daily UTC partition-maintenance run with a PostgreSQL transaction-level advisory lock. It ensures the current month and the next three months exist; configure `NUDGE_PARTITIONS_MONTHS_AHEAD` from 1 to 24 if a different lead time is needed. Alert on `NudgeNotificationPartitionMaintenanceFailed` and `NudgeNotificationPartitionMaintenanceStale`. The job deliberately fails if a target month's rows already landed in `notifications_default`; investigate and move those rows before retrying.

## Run locally

1. Copy `.env.example` to `.env`. Set `NOTIFY_ADMIN_TOKEN`, `NOTIFY_ENC_KEY` (base64 encoding of exactly 32 random bytes), and `NOTIFY_KEY_HMAC_SECRET` (at least 32 random characters). These are required for tenant bootstrap and notification acceptance. Keep `.env` out of source control.
2. Set the credentials and verified sender for at least one provider: `SENDGRID_API_KEY` + `EMAIL_FROM`, or `TWILIO_ACCOUNT_SID` + `TWILIO_AUTH_TOKEN` + `SMS_FROM`. To receive callbacks, configure the provider's callback URL at `NOTIFY_PUBLIC_BASE_URL`; SendGrid additionally requires `SENDGRID_EVENT_PUBLIC_KEY`. For Twilio, the URL must be publicly reachable over HTTPS.
3. Run `docker compose -f deploy\docker-compose.yml up --build`.

The local stack exposes Nudge through Nginx at `http://localhost:8080`, with PostgreSQL, Redis, and RabbitMQ behind it. Flyway applies the schema and seed data at application startup. Health probes are at `/actuator/health/liveness` and `/actuator/health/readiness`.

## Bootstrap a tenant

```powershell
$env:NOTIFY_ADMIN_TOKEN = "the-token-you-set-in-.env"
$admin = @{ Authorization = "Bearer $env:NOTIFY_ADMIN_TOKEN" }
$tenant = Invoke-RestMethod -Method Post -Uri http://localhost:8080/admin/tenants `
  -Headers $admin -ContentType application/json -Body '{"name":"Example","planId":"STARTER"}'
$key = Invoke-RestMethod -Method Post -Uri "http://localhost:8080/admin/tenants/$($tenant.id)/keys" `
  -Headers $admin
```

The returned API key is shown once. Create a template with `POST /v1/templates`, publish it with `POST /v1/templates/{name}/versions/1/publish` and `{"live":true}`, then send with `POST /v1/notifications`, a bearer API key, and an `Idempotency-Key` header.

## React dashboard

Rebuild the Compose stack, then open [http://localhost:8080/app/](http://localhost:8080/app/). Dashboard users belong to an existing tenant; the admin token and API keys are not dashboard credentials. Provision the first account using the `$admin` and `$tenant` from the bootstrap step (or use an existing tenant ID):

```powershell
$email = Read-Host 'Dashboard email'
$secret = Read-Host 'Dashboard password (at least 12 characters)' -AsSecureString
$credential = [pscredential]::new($email, $secret)
Invoke-RestMethod -Method Post -Uri "http://localhost:8080/admin/tenants/$($tenant.id)/dashboard-users" `
  -Headers $admin -ContentType application/json `
  -Body (@{ email = $email; password = $credential.GetNetworkCredential().Password } | ConvertTo-Json)
```

Sign in to browse notifications, inspect delivery attempts, or queue a real test notification. The test-send form lists live templates for the signed-in tenant. Dashboard login is rate-limited per account without placing email addresses in Redis keys. To work on the UI locally, run `npm ci` and `npm run dev` in `frontend` with Node 22 and the backend running on port 8080, then open `http://localhost:5173/app/`. The Docker image bundles the UI; a plain Maven build does not. In production, serve through HTTPS, set `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`, keep admin routes private, and run Flyway before deploying if runtime migrations are disabled.

## IDE HTTP client smoke tests

Open `http/admin.http` and run the requests in order. When prompted, use the `NOTIFY_ADMIN_TOKEN` value from your local `.env`; the response scripts save the tenant ID and API key as HTTP-client global variables. Then open `http/email-smoke.http` and run its requests in order, entering an email address you control when prompted for `recipientEmail`. The send request delivers a real email through SendGrid and may incur provider charges. The files use JetBrains HTTP Client response handlers and can also be adapted for other `.http` clients.

## Current implementation boundary

The backend includes tenant/key bootstrap and authentication, rate limiting, templates and rendering, idempotent notification acceptance, encryption and suppression checks, the outbox/RabbitMQ send path, provider callbacks, status/cancel APIs, janitor recovery, and signed client webhooks. The React dashboard supports account sign-in, history and detail, and test sends. Dashboard account recovery and management screens, sender-domain verification, provider lookup, Redis quota recovery, Kubernetes manifests, and the complete LLD test suite are not implemented yet.

The project currently retains the provided Maven layout instead of the LLD's proposed Gradle `backend/` directory. The runtime dependencies and Java/Spring versions follow the LLD.

## Automated checks

Use JDK 21 and start Docker Desktop, then run `.\mvnw.cmd clean verify` from PowerShell. `JAVA_HOME` must point to an installed JDK, not a removed installation. Tests use temporary PostgreSQL 16, RabbitMQ and Redis containers with random host ports; they do not use `.env`, the Compose database or real provider credentials. Docker Engine must support API 1.44 or later.

Coverage includes domain transitions, encryption, actual Flyway/JPA schema compatibility, concurrent idempotency, quota and key limits, template publication, cancellation, outbox reservations/retry exhaustion, callback monotonicity, recovery, webhook persistence and an authenticated HTTP flow. For fast, infrastructure-free checks use `.\mvnw.cmd "-Dtest=CryptoServiceTest,RecipientTest,NotificationTest" test`.

This is a maintainability and persistence refactor, not a certification of production readiness. Before a public launch, the remaining implementation boundary above still applies, alongside load/failure testing, deployment hardening, operational monitoring and backup/restore exercises.
