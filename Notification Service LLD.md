# Nudge: Notification Service Low-Level Design (LLD), Draft 1

# Nudge: Notification Service Low-Level Design (LLD), Version 2

Nudge is the application and product name. Companion to the HLD (Implementation Design, Version 5). Written so that a coding agent can build Nudge end to end from this document and the HLD together. **If the HLD and this document disagree, this document wins.**

---

## 0. How to use this document

- Build in the order in section 26. Each phase has a "done when" test.
- SQL examples describe the state and concurrency contracts. The current implementation uses JPA entity transitions under pessimistic row locks, with native SQL only for PostgreSQL-specific atomic operations. Preserve predicates, locking, transaction boundaries and retry semantics rather than copying SQL into controllers.
- Every value in angle brackets, such as `:id`, is a bind parameter.
- Times are UTC. IDs are ULIDs unless stated otherwise.
- Where something is not decided, it is listed in section 27 as an **Open** item, with the default to use until it is decided.

---

## 1. Scope

**In scope for the MVP:** email (SendGrid) and SMS (Twilio), sent through an async pipeline with an outbox, RabbitMQ priority queues, a state machine in Postgres, a janitor, provider callbacks, client webhooks, API keys, rate limits, monthly quotas, versioned templates, sender verification, suppression list, retention, and encryption.

**Out of scope for the MVP:** billing, push notifications, team members (one login per tenant at first), bring-your-own provider keys, scheduling for a future time, and campaigns (bulk sends from a file).

**The one rule everything follows:** Postgres is the source of truth. Redis and RabbitMQ make things fast. If either loses data, the system rebuilds from Postgres and never loses an accepted notification.

---

## 2. Stack and libraries

| Part | Choice | Notes |
| --- | --- | --- |
| Language | Java 21 | Records and sealed interfaces for outcomes |
| Framework | Spring Boot 3.3 | Web, Data JPA, AMQP, Data Redis, Validation, Actuator |
| Database | PostgreSQL 16 | Partitioning, conditional updates, `FOR UPDATE SKIP LOCKED` |
| Redis | Redis 7 | Lua scripts for rate limits |
| Queue | RabbitMQ 3.13 | Quorum queues, publisher confirms, dead-lettering |
| Persistence | Spring Data JPA / Hibernate | Entity transitions under row locks; repository-local native queries for conflict-safe inserts and queue reservations. Flyway owns DDL; Hibernate validates only. |
| Migrations | Flyway | Migrations live in `src/main/resources/db/migration` |
| IDs | `com.github.f4b6a3:ulid-creator` | Notification IDs are ULIDs |
| Circuit breaker | Resilience4j for call timing; open or closed state is stored in Redis (section 14) | Keeps all pods in agreement |
| Templates | `com.samskivert:jmustache` | Logic-less. Escapes values by default. |
| HTTP to providers | Spring `WebClient` | No vendor SDKs, so adapters are easy to test with WireMock |
| Encryption | JDK `javax.crypto` AES-GCM | Section 22 |
| Tests | JUnit 5, Testcontainers (Postgres, Redis, RabbitMQ), WireMock | Tests use the real services |
| Metrics | Micrometer with Prometheus registry | Section 23 |

**Queue note:** quorum queues do not support message priority. We use **three queues** (high, normal, low) instead.

---

## 3. Configuration and secrets

**Environment variables (secrets, never in git):**

| Variable | Purpose |
| --- | --- |
| `NOTIFY_DB_URL`, `NOTIFY_DB_USER`, `NOTIFY_DB_PASSWORD` | Postgres |
| `NOTIFY_REDIS_URL` | Redis |
| `NOTIFY_AMQP_URL` | RabbitMQ |
| `NOTIFY_ENC_KEY_ID`, `NOTIFY_ENC_KEY` | Current field-encryption key (base64, 32 bytes). Older keys are listed as `NOTIFY_ENC_KEY_<id>`. |
| `NOTIFY_KEY_HMAC_SECRET` | HMAC secret for recipient hashes |
| `SENDGRID_API_KEY` | SendGrid API key |
| `SENDGRID_EVENT_PUBLIC_KEY` | Public key for SendGrid signed event webhooks |
| `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN` | Twilio |
| `NOTIFY_ADMIN_TOKEN` | Bearer token for the internal admin API (section 20) |

**Application config:** section 15 holds the priority, janitor, timeout, and rate-limit settings. Those can change without code changes.

---

## 4. Code layout and rules

```
com.example.nudge
  common/        ULID, Clock, errors, enums, TenantContext
  api/           controllers, request DTOs, validation, error mapping
  auth/          API key filter, key hashing, key cache
  admin/         internal admin API (tenants, keys, plans)
  persistence/   JPA entities, repositories, database locking and retention queries
  template/      templates, versions, TemplateRenderer
  sender/        sender identities, verification
  notification/  AcceptService, IdempotencyService, StateTransitions, Janitor, CancelService
  outbox/        OutboxPoller, OutboxPublisher
  worker/        NotificationListener, NotificationProcessor
  routing/       RoutingService, HealthRegistry
  provider/      ProviderGateway, SendGridEmailAdapter, TwilioSmsAdapter
  callback/      CallbackController, InboxRepository, CallbackProcessor
  webhook/       WebhookEndpointService, WebhookDispatcher
  ratelimit/     RateLimiter, QuotaService
  suppression/   SuppressionService
  retention/     RetentionJob, PartitionJob
  security/      FieldCrypto, HmacHasher
  observability/ metrics, health indicators
```

**Rules:**

1. Controllers contain no persistence queries or transactions. Services coordinate transitions through JPA entities and repositories in `persistence/`; existing notification rows must be locked before mutation.
2. `provider/` never imports `notification/`. Adapters return `SendOutcome` only.
3. Every method that changes state runs inside a transaction, unless section 8 says otherwise.
4. Database access is confined to repositories. No SQL strings, JDBC row mapping, or connection management in controllers, workers, or services. Provider and queue network calls run outside database transactions.
5. Every external call has a timeout (section 15).

**Current repository layout:** the feature list above includes planned MVP packages. The implemented package inventory and end-to-end flow are documented in README. `Notification` owns delivery transitions, `Priority` owns delivery budgets, and claim-number fencing rejects stale worker results. Tenant locks serialize idempotency admission, cross-channel quotas and API-key limits. SQL below remains useful as a specification of database behavior, not as a requirement to bypass JPA.

---

## 5. Database schema (migration V1, part 1)

Times are `timestamptz`. Enum-like values are `text` with a `CHECK`.

### 5.1 Tenants, plans, keys

```sql
CREATE TABLE plans (
  id                  text PRIMARY KEY,               -- 'STARTER', 'PRO'
  rate_per_minute     int NOT NULL,
  monthly_quota       bigint NOT NULL,
  high_priority_share numeric(4,2) NOT NULL,          -- 0.20 means 20 percent
  channels            text[] NOT NULL,                -- {EMAIL,SMS}
  max_active_keys     int NOT NULL DEFAULT 3
);

CREATE TABLE tenants (
  id          uuid PRIMARY KEY,
  name        text NOT NULL,
  plan_id     text NOT NULL REFERENCES plans(id),
  status      text NOT NULL CHECK (status IN ('ACTIVE','SUSPENDED')),
  created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
  id            uuid PRIMARY KEY,
  tenant_id     uuid NOT NULL REFERENCES tenants(id),
  key_hash      bytea NOT NULL UNIQUE,              -- SHA-256 of the full key
  key_prefix    text NOT NULL,                      -- first 12 characters, for display
  status        text NOT NULL CHECK (status IN ('ACTIVE','REVOKED')),
  created_at    timestamptz NOT NULL DEFAULT now(),
  last_used_at  timestamptz,
  revoked_at    timestamptz
);
CREATE INDEX api_keys_tenant_idx ON api_keys (tenant_id);
```

### 5.2 Senders and suppression

```sql
CREATE TABLE sender_identities (
  id           uuid PRIMARY KEY,
  tenant_id    uuid NOT NULL REFERENCES tenants(id),
  channel      text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  value        text NOT NULL,                       -- domain, or SMS sender name or number
  provider_id  text NOT NULL,
  status       text NOT NULL CHECK (status IN ('PENDING','VERIFIED','FAILED')),
  dns_records  jsonb,
  verified_at  timestamptz,
  checked_at   timestamptz,
  UNIQUE (channel, value)
);

CREATE TABLE suppressions (
  tenant_id       uuid NOT NULL REFERENCES tenants(id),
  channel         text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  recipient_hash  bytea NOT NULL,                  -- HMAC of the normalised address
  reason          text NOT NULL CHECK (reason IN ('HARD_BOUNCE','COMPLAINT','UNSUBSCRIBE','MANUAL')),
  created_at      timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, channel, recipient_hash)
);
```

### 5.3 Templates

```sql
CREATE TABLE templates (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  name             text NOT NULL,
  channel          text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  sensitive        boolean NOT NULL DEFAULT false,
  live_version_id  uuid,
  UNIQUE (tenant_id, name)
);

CREATE TABLE template_versions (
  id                   uuid PRIMARY KEY,
  template_id          uuid NOT NULL REFERENCES templates(id),
  version_no           int NOT NULL CHECK (version_no >= 1),
  subject              text,                       -- email only
  text_body            text NOT NULL,
  html_body            text,                       -- email only, optional
  variables            text[] NOT NULL,            -- names the bodies use
  status               text NOT NULL CHECK (status IN ('DRAFT','PUBLISHED','ARCHIVED')),
  sms_registration_id  text,
  published_at         timestamptz,
  UNIQUE (template_id, version_no)
);

CREATE FUNCTION template_version_frozen() RETURNS trigger AS $$
BEGIN
  IF OLD.status <> 'DRAFT' AND (
       NEW.subject IS DISTINCT FROM OLD.subject OR
       NEW.text_body IS DISTINCT FROM OLD.text_body OR
       NEW.html_body IS DISTINCT FROM OLD.html_body OR
       NEW.variables IS DISTINCT FROM OLD.variables) THEN
    RAISE EXCEPTION 'published template version is immutable';
  END IF;
  RETURN NEW;
END $$ LANGUAGE plpgsql;

CREATE TRIGGER template_version_frozen_trg
  BEFORE UPDATE ON template_versions
  FOR EACH ROW EXECUTE FUNCTION template_version_frozen();
```

### 5.4 Idempotency keys (not partitioned)

```sql
CREATE TABLE idempotency_keys (
  tenant_id        uuid NOT NULL REFERENCES tenants(id),
  idem_key         text NOT NULL CHECK (char_length(idem_key) BETWEEN 1 AND 255),
  notification_id  char(26) NOT NULL,
  request_hash     bytea NOT NULL,
  created_at       timestamptz NOT NULL DEFAULT now(),
  expires_at       timestamptz NOT NULL,              -- created_at + 24 hours
  PRIMARY KEY (tenant_id, idem_key)
);
CREATE INDEX idempotency_keys_expiry_idx ON idempotency_keys (expires_at);
```

---

*Section 5.5 onward (notifications, attempts, outbox, inbox, providers, webhooks, usage) is in the next part of this document.*

### 5.5 Notifications (partitioned by month)

```sql
CREATE TABLE notifications (
  id                   char(26) NOT NULL,              -- ULID, created by us
  tenant_id            uuid NOT NULL,
  channel              text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  priority             text NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
  sensitive            boolean NOT NULL DEFAULT false,
  recipient_enc        bytea NOT NULL,                 -- encrypted address or number
  recipient_hash       bytea NOT NULL,                 -- HMAC, for suppression lookups
  recipient_masked     text NOT NULL,                  -- for logs and the dashboard
  template_version_id  uuid,                           -- null for raw sends (if allowed)
  sender_identity_id   uuid,
  content_enc          bytea,                          -- encrypted JSON {subject, text, html}; wiped at final_at
  status               text NOT NULL CHECK (status IN ('QUEUED','CLAIMED','SENDING','SENT','DELIVERED','FAILED')),
  status_reason        text,
  claims               int NOT NULL DEFAULT 0,         -- every claim, used as the attempt number
  attempts             int NOT NULL DEFAULT 0,         -- real tries; refunded on deferral
  deferrals            int NOT NULL DEFAULT 0,         -- throttles and no-provider waits
  max_attempts         int NOT NULL,
  give_up_at           timestamptz NOT NULL,
  lease_until          timestamptz,                    -- set while CLAIMED
  stuck_after          timestamptz NOT NULL,           -- when the janitor should look at this row
  client_idem_key      text NOT NULL,
  final_at             timestamptz,                    -- set when DELIVERED or FAILED
  created_at           timestamptz NOT NULL,
  updated_at           timestamptz NOT NULL,
  PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX notifications_tenant_time_idx ON notifications (tenant_id, created_at DESC);
CREATE INDEX notifications_open_idx ON notifications (stuck_after)
  WHERE status IN ('QUEUED','CLAIMED','SENDING','SENT');
```

**Rules for `stuck_after`** (set by the code in the same update that sets the status):

| Status set | `stuck_after` |
| --- | --- |
| `QUEUED` (on accept) | `now() + 2 minutes` (time for the outbox to publish) |
| `CLAIMED` | `now() + 60 seconds` (the lease) |
| `SENDING` | `now() + wait for the priority` (10 s, 60 s, or 5 min) |
| `SENT` | `now() + 1 hour` |
| Final (`DELIVERED`, `FAILED`) | `NULL` is not allowed, so use `now()`; the row is out of the index |

The partial index covers only open rows, so the janitor reads a small index.

**Other notes:**

- The partitioned primary key includes `created_at`. ULIDs are unique by construction, and the app checks the ULID at creation.
- Partitions are created by `PartitionJob` (section 21). A `default` partition catches late rows, and an alert fires if it gets any.
- `content_enc` is set once at accept (after rendering) and never changes. Section 20 explains the wipe.

### 5.6 Attempts (not partitioned)

```sql
CREATE TABLE attempts (
  id                   bigserial PRIMARY KEY,
  notification_id      char(26) NOT NULL,
  attempt_no           int NOT NULL CHECK (attempt_no >= 1),   -- equals notifications.claims at claim time
  provider_id          text NOT NULL,
  provider_message_id  text,
  status               text NOT NULL CHECK (status IN ('SENDING','SENT','DELIVERED','FAILED','ABANDONED','DEFERRED')),
  error_code           text,
  error_detail         text,
  created_at           timestamptz NOT NULL DEFAULT now(),
  updated_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (notification_id, attempt_no),
  UNIQUE (provider_id, provider_message_id)           -- Postgres allows repeated NULLs
);
CREATE INDEX attempts_created_idx ON attempts (created_at);
```

- `ABANDONED`: the janitor stopped waiting for this attempt and queued a new one. A callback can still move it to `DELIVERED`.
- `DEFERRED`: nothing was accepted by the provider (throttle, login error, no provider). The notification's `attempts` is refunded, and `deferrals` goes up.

### 5.7 Outbox

```sql
CREATE TABLE outbox (
  id                bigserial PRIMARY KEY,
  notification_id   char(26) NOT NULL,
  created_at_n      timestamptz NOT NULL,                -- the notification's created_at
  priority          text NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
  status            text NOT NULL CHECK (status IN ('NEW','PUBLISHED','FAILED','CANCELLED')),
  publish_attempts  int NOT NULL DEFAULT 0,
  next_attempt_at   timestamptz NOT NULL DEFAULT now(),
  created_at        timestamptz NOT NULL DEFAULT now(),
  published_at      timestamptz
);
CREATE INDEX outbox_ready_idx ON outbox (priority, next_attempt_at, id) WHERE status = 'NEW';
CREATE INDEX outbox_published_idx ON outbox (published_at) WHERE status = 'PUBLISHED';
```

A `CANCELLED` row is one the janitor or a callback has made unnecessary (for example, provider evidence arrived). The worker would skip it anyway.

### 5.8 Inbox (provider events)

```sql
CREATE TABLE inbox_events (
  id            bigserial PRIMARY KEY,
  source        text NOT NULL,                         -- 'sendgrid' or 'twilio'
  event_id      text NOT NULL,
  payload       jsonb NOT NULL,
  received_at   timestamptz NOT NULL DEFAULT now(),
  processed_at  timestamptz,
  UNIQUE (source, event_id)
);
CREATE INDEX inbox_unprocessed_idx ON inbox_events (received_at) WHERE processed_at IS NULL;
```

### 5.9 Providers, routing, usage

```sql
CREATE TABLE providers (
  id               text PRIMARY KEY,                    -- 'sendgrid', 'twilio'
  channel          text NOT NULL,
  enabled          boolean NOT NULL DEFAULT true,
  supports_lookup  boolean NOT NULL DEFAULT false,
  cost_score       numeric NOT NULL,
  speed_score      numeric NOT NULL,
  quality_score    numeric NOT NULL
);

CREATE TABLE routing_rules (
  channel         text NOT NULL,
  priority        text NOT NULL,
  cost_weight     numeric NOT NULL,
  speed_weight    numeric NOT NULL,
  quality_weight  numeric NOT NULL,
  PRIMARY KEY (channel, priority)
);

CREATE TABLE usage_counters (
  tenant_id   uuid NOT NULL,
  month       char(7) NOT NULL,                         -- '2026-11'
  channel     text NOT NULL,
  sent_count  bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, month, channel)
);
```

### 5.10 Webhooks to clients

```sql
CREATE TABLE webhook_endpoints (
  id                  uuid PRIMARY KEY,
  tenant_id           uuid NOT NULL REFERENCES tenants(id),
  url                 text NOT NULL,
  signing_secret_enc  bytea NOT NULL,
  status              text NOT NULL CHECK (status IN ('ACTIVE','DISABLED'))
);

CREATE TABLE webhook_deliveries (
  id               uuid PRIMARY KEY,
  endpoint_id      uuid NOT NULL REFERENCES webhook_endpoints(id),
  event_id         text NOT NULL UNIQUE,
  notification_id  char(26) NOT NULL,
  payload          jsonb NOT NULL,                         -- no message content, only status
  status           text NOT NULL CHECK (status IN ('PENDING','DELIVERED','GAVE_UP')),
  tries            int NOT NULL DEFAULT 0,
  next_try_at      timestamptz NOT NULL DEFAULT now(),
  last_error       text,
  created_at       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX webhook_due_idx ON webhook_deliveries (next_try_at) WHERE status = 'PENDING';
```

### 5.11 Migration V1 summary

V1 creates everything in 5.1 to 5.10, the partition for the current month, the partition for next month, and the `default` partition. Seed rows: the `STARTER` and `PRO` plans, and the routing rules and providers (section 17).

---

## 6. Enums, ranks, and rules in code

```java
public enum Channel { EMAIL, SMS, PUSH }
public enum Priority { HIGH, NORMAL, LOW }
public enum NotificationStatus { QUEUED, CLAIMED, SENDING, SENT, DELIVERED, FAILED }
public enum AttemptStatus { SENDING, SENT, DELIVERED, FAILED, ABANDONED, DEFERRED }
public enum OutboxStatus { NEW, PUBLISHED, FAILED, CANCELLED }
public enum FailureReason {
    INVALID_RECIPIENT, PROVIDER_REJECTED, RETRIES_EXHAUSTED, EXPIRED,
    CANCELLED, SUPPRESSED, SENDER_NOT_VERIFIED, TENANT_SUSPENDED,
    TEMPLATE_ERROR, DEFERRALS_EXHAUSTED
}
```

**Rank for forward-only checks** (used in `CallbackProcessor` and anywhere else a status can be replaced): `QUEUED=1, CLAIMED=2, SENDING=3, SENT=4, DELIVERED=5, FAILED=5`. A change is applied only if the new rank is higher than the current rank. `DELIVERED` and `FAILED` are final and never change.

**Exception to forward-only:** a notification may move from `CLAIMED` or `SENDING` back to `QUEUED` (a retry, a deferral, or a janitor requeue). That is the only backward move. It always creates a new outbox row in the same transaction.

---

*Section 7 onward (accept flow, outbox, worker, callbacks, janitor, queues, Redis, providers, routing, webhooks, API, admin, retention, security, observability, failure map, build order, open items) is in the next part of this document.*

## 7. Accept flow (`POST /v1/notifications`)

The whole request runs in the API pod. It must finish in under 200 ms at p99.

### 7.1 Steps, in order

1. **Authenticate** (`ApiKeyAuthFilter`): hash the bearer key, look it up in the Redis key cache, then in Postgres. Unknown or revoked: `401`. Tenant suspended: `403 FORBIDDEN_PLAN`.
2. **Rate limit** (section 14): token bucket for the key. Over the limit: `429 RATE_LIMITED` with `Retry-After`.
3. **Parse and shape-check** the body (section 19.1). Failure: `400 VALIDATION_FAILED` with details. The `Idempotency-Key` header is required: missing is `400`.
4. **Idempotency lookup** (section 7.2). If found: return the stored result (step 7.2 explains `202` or `409`). Do not do steps 5 to 9 again.
5. **Plan check:** the channel must be in the plan's `channels`. Otherwise `403 FORBIDDEN_PLAN`.
6. **Sender check:** if `sender` is given, it must be `VERIFIED` for this tenant and channel. Otherwise `400 SENDER_NOT_VERIFIED`. If not given, use the shared sender of the provider (config).
7. **Recipient check:** normalise (email: trim and lowercase; SMS: must be E.164). Compute `recipient_hash`. If the hash is in `suppressions` for this tenant and channel: `422 RECIPIENT_SUPPRESSED`.
8. **Template and render:** load the live version of the template for this tenant. Check that every name in `variables` (the version's list) is provided, and that no extra names are given. Render `subject`, `text_body`, `html_body` with `jmustache` (escaping on). Any error: `400 TEMPLATE_VARIABLE_MISSING` or `400 TEMPLATE_RENDER_ERROR`. If the request says `version`, use that published version instead of the live one.
9. **Quota check** (section 14): if the monthly quota is used up: `429 QUOTA_EXCEEDED`. If the priority is `HIGH` and the high-priority share is used up, store the notification as `NORMAL` (the HLD rule). Quota is charged here, once, for each notification accepted.
10. **Write** (one transaction, section 7.2).
11. **Reply** `202 Accepted` with the body in section 18.1.

**Why render at accept:** the error for a missing variable is returned to the client at once, nothing is queued, and a retry always sends the same content. The worker never renders.

### 7.2 The transaction (step 10)

```sql
-- 1. the idempotency key (unique per tenant)
INSERT INTO idempotency_keys (tenant_id, idem_key, notification_id, request_hash, expires_at)
VALUES (:tenant, :idem_key, :id, :request_hash, now() + interval '24 hours');

-- 2. the notification, with its encrypted content
INSERT INTO notifications (id, tenant_id, channel, priority, sensitive, recipient_enc, recipient_hash,
    recipient_masked, template_version_id, sender_identity_id, content_enc, status, claims, attempts,
    deferrals, max_attempts, give_up_at, stuck_after, client_idem_key, created_at, updated_at)
VALUES (:id, :tenant, :channel, :priority, :sensitive, :recipient_enc, :recipient_hash,
    :recipient_masked, :template_version_id, :sender_identity_id, :content_enc, 'QUEUED', 0, 0,
    0, :max_attempts, :give_up_at, now() + interval '2 minutes', :idem_key, :created_at, :created_at);

-- 3. the outbox row (same transaction, so it cannot be lost)
INSERT INTO outbox (notification_id, created_at_n, priority, status)
VALUES (:id, :created_at, :priority, 'NEW');
```

`:created_at` is the time we accept the request (UTC). The ULID for `:id` uses the same time.

**Conflict on step 1 (same key, same tenant):** the transaction rolls back. Then read the existing row:

- Same `request_hash`: return `202` with the existing notification ID and its current status. (Nothing new is created.)
- Different `request_hash`: `409 IDEMPOTENCY_CONFLICT`.

**Concurrent duplicate requests** (two pods, same key): the second insert waits for the first transaction, then fails on the unique key. The result is the same as above.

`request_hash` is the SHA-256 of the canonical JSON of the request body (keys sorted, whitespace removed, `idempotency` header excluded).

---

## 8. Outbox publisher

Runs in every API pod. There is one loop per priority with its own poll interval (section 13.1).

### 8.1 Steps for one batch

1. **Soft-lock** a batch of ready rows in a short transaction (commit before talking to RabbitMQ):

```sql
UPDATE outbox SET next_attempt_at = now() + interval '30 seconds'
WHERE id IN (
  SELECT id FROM outbox
  WHERE status = 'NEW' AND priority = :priority AND next_attempt_at <= now()
  ORDER BY id
  LIMIT 200
  FOR UPDATE SKIP LOCKED
)
RETURNING id, notification_id, created_at_n, priority;
```

2. **Publish** each row to exchange `notif.direct` with routing key `high`, `normal`, or `low` (from the priority). Message body is JSON: `{"notificationId": ..., "createdAt": ..., "tenantId": ..., "priority": ..., "schemaVersion": 1}`. Persistent. Publisher confirms on. Wait for the confirm, up to 5 seconds.
3. **On confirm:** `UPDATE outbox SET status = 'PUBLISHED', published_at = now() WHERE id = :id AND status = 'NEW';`
4. **On nack, return, or timeout:** `publish_attempts = publish_attempts + 1`, `next_attempt_at = now() + least(2^publish_attempts seconds, 60 seconds)`. After 10 tries: `status = 'FAILED'`, and an alert fires.
5. A batch that is full (200 rows) is followed immediately by another batch. An empty batch waits for the poll interval.

**Why the soft lock:** the database transaction ends before RabbitMQ is called, so no database lock is held during network calls. If a pod dies mid-batch, the rows become ready again after 30 seconds. A second publish is harmless, because the worker's claim (section 9) skips it.

**Cancelled rows:** a row with `status = 'CANCELLED'` is never published. The poller ignores it.

---

## 9. Worker

`NotificationListener` has one `@RabbitListener` per queue, with the thread count from section 13.1. Ack mode is manual.

### 9.1 Claim

```sql
UPDATE notifications
SET status = 'CLAIMED',
    lease_until = now() + interval '60 seconds',
    stuck_after = now() + interval '60 seconds',
    claims = claims + 1,
    attempts = attempts + 1,
    updated_at = now()
WHERE id = :id AND created_at = :created_at AND status = 'QUEUED'
RETURNING claims, attempts, deferrals, max_attempts, give_up_at, channel, priority, tenant_id, sensitive;
```

- **0 rows:** another worker has it, it was cancelled, or it is final. Ack and stop.

### 9.2 Pre-send checks (in code, after the claim)

Run in this order. The first failure ends the job:

| Check | If it fails |
| --- | --- |
| Tenant is `ACTIVE` (cached) | Final `FAILED` with `TENANT_SUSPENDED` |
| `now() > give_up_at` | Final `FAILED` with `EXPIRED` |
| `attempts > max_attempts` | Final `FAILED` with `RETRIES_EXHAUSTED` |
| Recipient not in `suppressions` (deep check, by `recipient_hash`) | Final `FAILED` with `SUPPRESSED` |
| Sender still `VERIFIED` (if one was used) | Final `FAILED` with `SENDER_NOT_VERIFIED` |
| Routing returns at least one provider | Defer (9.4) with `NO_PROVIDER`, delay 30 s |
| Provider token bucket allows a send (Redis) | Defer, delay = the bucket's wait time |
| Tenant concurrency cap allows a send (Redis `conc:{tenant}`) | Defer, delay 5 s |

**Final failure** means: set the status to `FAILED`, set `status_reason`, set `final_at = now()`, set `content_enc = NULL`, set `stuck_after = now()`, and set any open outbox row to `CANCELLED`. All in one transaction, with `WHERE status IN ('CLAIMED','QUEUED','SENDING')`.

### 9.3 Start sending (before the provider call)

One transaction, **committed before the call**:

```sql
INSERT INTO attempts (notification_id, attempt_no, provider_id, status)
VALUES (:id, :claims, :provider, 'SENDING')
ON CONFLICT (notification_id, attempt_no) DO NOTHING;

UPDATE notifications
SET status = 'SENDING',
    stuck_after = now() + (:wait_for_priority || ' seconds')::interval,
    updated_at = now()
WHERE id = :id AND created_at = :created_at AND status = 'CLAIMED' AND lease_until > now();
```

- The second statement must change 1 row. If it changes 0 rows, the lease ran out: stop, do not call the provider, and ack. The janitor sees the claim as expired.
- `:wait_for_priority` is 10, 60, or 300 (section 13.1).

### 9.4 Call the provider and record the answer

1. Decrypt `content_enc` and the recipient in memory.
2. Call the provider through its adapter (section 16). Pass the tag: notification ID and attempt number.
3. Map the result, then apply the matching change in one transaction (table below). Then ack.

| `SendOutcome` | Attempt row | Notification row | Ack |
| --- | --- | --- | --- |
| `Accepted(msgId)` | `SENT`, `provider_message_id = msgId` | `SENT`, `stuck_after = now() + 1 hour`, only if status is `SENDING` | Yes |
| `Rejected(INVALID_RECIPIENT)` | `FAILED`, error code | Final `FAILED` with `PROVIDER_REJECTED`, wipe content | Yes |
| `Rejected(PROVIDER_AUTH)` | `DEFERRED` | Defer (9.5), and open the circuit, and alert | Yes |
| `Throttled(retryAfter)` | `DEFERRED` | Defer with `delay = retryAfter` | Yes |
| `NotSent(cause)` | `DEFERRED` | Defer with a 10 s delay | Yes |
| `Unknown(cause)` | Stays `SENDING` | Stays `SENDING` (its `stuck_after` is already set) | Yes |

**Unknown** is the careful case. Nudge does not retry it. A verified provider callback can settle the attempt before the janitor finalizes it after `stuck_after` (section 11).

### 9.5 Defer (no attempt was made, nothing was accepted)

One transaction:

```sql
UPDATE attempts SET status = 'DEFERRED', error_code = :code, updated_at = now()
WHERE notification_id = :id AND attempt_no = :claims AND status = 'SENDING';

UPDATE notifications
SET status = 'QUEUED',
    lease_until = NULL,
    attempts = GREATEST(attempts - 1, 0),          -- refund: this was not a real try
    deferrals = deferrals + 1,
    stuck_after = now() + (:delay || ' seconds')::interval,
    updated_at = now()
WHERE id = :id AND created_at = :created_at AND status IN ('CLAIMED','SENDING');
```

Then insert an outbox row (`status = 'NEW'`, `next_attempt_at = now() + :delay`).

If `deferrals` is now above 50, do a final `FAILED` with `DEFERRALS_EXHAUSTED` instead of requeueing. The give-up time still applies to every path.

**Why deferrals do not count as tries:** a throttle or a login problem is our capacity or our configuration, not a failure of the message. The client should not lose a retry because of it.

### 9.6 What the worker never does

- It never calls the provider after the lease has run out (9.3).
- It never retries inside the process. Every retry goes back through the outbox, so all retry counting is in one place.
- It never reads or writes `attempts` except through the statements in this section.

---

*Section 10 onward (callbacks, janitor, cancel, queues and timings, Redis, providers, routing, webhooks, API, admin, retention, security, observability, failure map, build order, open items) is in the next part of this document.*

---

## 10. Provider callbacks (provider to us)

### 10.1 Receive

`POST /v1/provider-callbacks/{provider}` (no API key; signature is the check).

1. **Verify the signature** for that provider. Twilio: `X-Twilio-Signature` (HMAC-SHA1 of the full URL plus sorted POST parameters, using the auth token). SendGrid: the signed event webhook (ECDSA, header `X-Twilio-Email-Event-Webhook-Signature` style per SendGrid docs, verified with `SENDGRID_EVENT_PUBLIC_KEY`). Wrong or missing: `403`, nothing saved.
2. **Parse** each event. For each one:

```sql
INSERT INTO inbox_events (source, event_id, payload)
VALUES (:source, :event_id, :payload)
ON CONFLICT (source, event_id) DO NOTHING;
```

3. **Reply `2xx` only after the insert commits.** A crash before this means the provider sends again.

**Event IDs:** SendGrid `sg_event_id`. Twilio: `MessageSid` plus `MessageStatus`.

**The tag:** our sends carry the notification ID and attempt number. SendGrid: `custom_args` `{notification_id, attempt_no}`. Twilio: the `StatusCallback` URL includes `?nid=...&att=...`, which the signature covers. The provider message ID is the backup match.

### 10.2 Process (inbox processor, every pod, every second)

For each unprocessed row (`processed_at IS NULL`, oldest first, batch of 100, `FOR UPDATE SKIP LOCKED`):

1. **Map the event** to a target status. Table in 10.3.
2. **Find the attempt**, by the tag first, then by `(provider_id, provider_message_id)`. Not found: leave the row unprocessed. Retry it next loop. After 1 hour unmatched: mark processed and log a warning. (The send result is probably still being saved.)
3. **Move the attempt forward only:**

```sql
UPDATE attempts
SET status = :new_status, error_code = :err, updated_at = now(),
    provider_message_id = COALESCE(provider_message_id, :provider_msg_id)
WHERE id = :attempt_id
  AND status IN ('SENDING','SENT','DELIVERED','FAILED','ABANDONED','DEFERRED')
  AND (:new_rank > CASE status WHEN 'SENDING' THEN 3 WHEN 'DEFERRED' THEN 3 WHEN 'ABANDONED' THEN 3
                              WHEN 'SENT' THEN 4 WHEN 'DELIVERED' THEN 5 WHEN 'FAILED' THEN 5 END);
```

If it changes 0 rows, the attempt is already at or beyond that status. Continue to step 4 anyway, because the notification may still need recomputing.

4. **Recompute the notification** (same transaction, lock the row first with `SELECT ... FOR UPDATE`):
   - If any attempt of this notification is `DELIVERED`: notification `DELIVERED`, `final_at = now()`, wipe content.
   - Else if the notification is `FAILED`: leave it. Final.
   - Else if the newest attempt is `FAILED` (not deferred) and no attempt is `SENDING`: notification `FAILED` with `PROVIDER_REJECTED`, `final_at`, wipe content.
   - Else if there is an attempt in `SENT`, and the notification is `QUEUED`, `CLAIMED`, or `SENDING`: **provider evidence wins.** Set the notification to `SENT` (`stuck_after = now() + 1 hour`). Set any `NEW` outbox row for it to `CANCELLED`. A queued retry is then skipped.

   Each of these uses the forward-only check (section 6), so an older event cannot move a status back.
5. **If the notification became `DELIVERED` or `FAILED`:** insert a `webhook_deliveries` row for each `ACTIVE` endpoint of the tenant whose `events` list includes that event (section 18).
6. **Mark the inbox row** `processed_at = now()`.

All of 2 to 6 run in one transaction per inbox row.

### 10.3 Event map

| Source | Event | Target attempt status | Notes |
| --- | --- | --- | --- |
| SendGrid | `processed`, `deferred` | `SENT` | Deferred means the provider will retry, so it is still in progress |
| SendGrid | `delivered` | `DELIVERED` |  |
| SendGrid | `bounce` (hard), `dropped` | `FAILED`, reason `PROVIDER_REJECTED` | Hard bounce also adds a suppression row (section 16.4) |
| SendGrid | `bounce` (soft), `blocked` | `SENT` | Soft bounce is tried again by the provider |
| SendGrid | `spamreport` | `DELIVERED`, plus a suppression row (`COMPLAINT`) | Delivered happened, the complaint is recorded |
| SendGrid | `unsubscribe` | Suppression row (`UNSUBSCRIBE`) only | No change to the attempt |
| Twilio | `queued`, `accepted`, `sending`, `sent` | `SENT` |  |
| Twilio | `delivered` | `DELIVERED` |  |
| Twilio | `undelivered`, `failed` | `FAILED`, reason `PROVIDER_REJECTED` |  |

An event not in this table is logged and marked processed. It changes nothing.

---

## 11. Janitor (every pod, every 10 seconds)

Every janitor action runs in its own transaction, in batches of 200. Each action picks rows with `FOR UPDATE SKIP LOCKED`, so pods do not wait for each other. Each change is conditional on the status the action expects. Two pods running the same action cannot both change a row.

### 11.1 Action A: expired claims

A worker claimed the job and died before calling the provider. Nothing was sent, so the claim is safe to undo.

```sql
WITH picked AS (
  SELECT id, created_at FROM notifications
  WHERE status = 'CLAIMED' AND stuck_after < now()
  ORDER BY stuck_after
  LIMIT 200 FOR UPDATE SKIP LOCKED
)
UPDATE notifications n
SET status = 'QUEUED',
    lease_until = NULL,
    attempts = GREATEST(n.attempts - 1, 0),     -- refund the claim: no try was made
    stuck_after = now() + interval '2 minutes',
    updated_at = now()
FROM picked p
WHERE n.id = p.id AND n.created_at = p.created_at AND n.status = 'CLAIMED'
RETURNING n.id, n.created_at, n.priority;
```

For each returned row, insert an outbox row (`status = 'NEW'`, same priority, `next_attempt_at = now()`).

### 11.2 Action B: sends with an unknown outcome

The worker commits `SENDING` and the provider attempt before HTTP I/O. A crash after that commit is ambiguous even if the HTTP call never started. Broker redelivery does not reclaim a `SENDING` notification; the HTTP client does not transparently retry the send. The notification ID and claim number correlate verified callbacks; they are not provider idempotency keys.

After `stuck_after`, the janitor locks an unresolved `SENDING` row, marks the attempt `ABANDONED`, finalizes the notification as `FAILED / PROVIDER_OUTCOME_UNKNOWN`, cancels pending outbox rows, and enqueues the failure event in the same transaction. It creates no new send intent. Late callbacks may update attempt evidence but cannot rewrite a terminal notification. `FAILED` here means unconfirmed, not proven undelivered.

The current SendGrid and Twilio adapters do not offer a reliable post-timeout lookup by Nudge attempt ID. Supporting a future automatic resend requires an explicit provider guarantee that the operation was not accepted or that repeating it is idempotent.

### 11.3 Action C: queued too long

A `QUEUED` row whose `stuck_after` has passed (about 2 minutes) means its outbox row is probably lost or stuck.

- If `give_up_at` has passed: final `FAILED` with `EXPIRED`.
- Else, if there is no `NEW` outbox row for it, insert one. (If there is one, leave it: the poller will publish it.)

```sql
SELECT n.id, n.created_at, n.priority FROM notifications n
WHERE n.status = 'QUEUED' AND n.stuck_after < now()
  AND NOT EXISTS (SELECT 1 FROM outbox o WHERE o.notification_id = n.id AND o.status = 'NEW')
LIMIT 200 FOR UPDATE OF n SKIP LOCKED;
```

After inserting the outbox row, set `stuck_after = now() + interval '2 minutes'` on the notification.

### 11.4 Action D: sent with no final status

`SENT` with `stuck_after` passed (1 hour): if the provider supports lookup, look it up and record any answer as in step 10.2. Then set `stuck_after = now() + interval '24 hours'`. Keep the row in `SENT`. A late callback can still settle it. This check repeats daily while the row is open.

### 11.5 Action E: safety cleanup

- Final rows (`final_at` set) whose `content_enc` is not NULL: set `content_enc = NULL`. (The normal path already does this. This is a safety net.)
- Outbox rows `PUBLISHED` older than 1 day: delete. Other cleanup (idempotency keys, inbox, webhook deliveries) is in section 21.

### 11.6 What the janitor does not do

- It never calls the provider to send.
- It never changes a `DELIVERED` or `FAILED` row.
- It never runs outside the rules in this section. If you think an action is missing, add it here first.

---

## 12. Cancel (`POST /v1/notifications/{id}/cancel`)

```sql
UPDATE notifications
SET status = 'FAILED', status_reason = 'CANCELLED', final_at = now(),
    content_enc = NULL, stuck_after = now(), updated_at = now()
WHERE id = :id AND created_at = :created_at AND tenant_id = :tenant AND status = 'QUEUED';

UPDATE outbox SET status = 'CANCELLED' WHERE notification_id = :id AND status = 'NEW';
```

Run both in one transaction. Zero rows on the first statement: look up the current status and return `409 NOT_CANCELLABLE` with it. The `created_at` is taken from the ULID, so the partition is found directly.

Once a notification is `CLAIMED` or later, it cannot be cancelled.

---

## 13. Queues, timings, and priorities

### 13.1 Priority policy (in config, section 15)

| Setting | HIGH | NORMAL | LOW |
| --- | --- | --- | --- |
| RabbitMQ queue | `notif.high` | `notif.normal` | `notif.low` |
| Outbox poll interval | 100 ms | 500 ms | 2 s |
| Max attempts | 3 | 5 | 6 |
| Wait when outcome is unknown (`stuck_after` in SENDING) | 10 s | 60 s | 300 s |
| Give up after (from accept) | 2 min | 1 hour | 24 hours |
| Share of monthly quota | 20 % | 100 % | 100 % |
| Consumer threads per pod | 4 | 4 | 2 |
| Prefetch per consumer | 10 | 20 | 20 |

Waits in the table get random jitter of plus or minus 25 %, applied in code when `stuck_after` is set.

### 13.2 RabbitMQ topology (declared at startup)

- Exchange `notif.direct`, type direct, durable. Bindings: `high` to `notif.high`, `normal` to `notif.normal`, `low` to `notif.low`.
- Queues `notif.high`, `notif.normal`, `notif.low`: type `quorum`, durable, argument `x-dead-letter-exchange = notif.dlx`.
- Exchange `notif.dlx`, type fanout, durable. Queue `notif.dlq`, type `quorum`, durable.
- Messages persistent, `content_type = application/json`.
- Publisher confirms on. The `mandatory` flag is on. A returned message is treated as a nack.
- Consumers: manual ack. `basicReject(requeue=false)` sends the message to `notif.dlq`. The worker uses that only for a message it cannot parse.

**There are no retry queues.** Retries are the outbox plus the janitor (section 9.5 and 11).

### 13.3 Thread and batch sizes

Set with the values in 13.1. One pod with the defaults handles about 40 sends per second at 0.5 s per send (4 + 4 + 2 threads, with headroom). Scale by adding pods.

---

## 14. Redis

| Key | Type | Purpose | Expiry |
| --- | --- | --- | --- |
| `rl:{tenant}:{keyId}` | hash `tokens`, `ts` | Token bucket for the API key | 2 min, refreshed on use |
| `quota:{tenant}:{yyyy-mm}` | counter | Accepted notifications this month | 2 months |
| `quota:{tenant}:{yyyy-mm}:high` | counter | High-priority accepted this month | 2 months |
| `apikey:{sha256hex}` | hash `tenantId`, `status`, `keyId` | Key lookup cache | 5 min |
| `health:{provider}` | hash of 60 s buckets (`ok`, `fail`) | Health over the last 10 min | 10 min |
| `circuit:{provider}` | hash `state` (`CLOSED`, `OPEN`, `HALF_OPEN`), `openUntil` | Circuit breaker, shared by all pods | Set when open |
| `pbucket:{provider}` | hash `tokens`, `ts` | Provider-wide send rate (token bucket) | 2 min |
| `conc:{tenant}` | counter | Concurrent sends for a tenant | 60 s, refreshed |
| `usage-flush` | lock | One pod flushes quota counters | 25 s |

### 14.1 Token bucket (rate limit, provider limit)

One Lua script, run with `EVALSHA`. It refills by elapsed time, takes one token if there is one, and returns `{allowed, tokens_left, wait_ms}`. Used for the API key limit (`rl:` key, capacity = `rate_per_minute`, refill = capacity per 60 s) and the provider limit (`pbucket:` key, config value per provider).

Response headers on every API reply: `X-RateLimit-Limit`, `X-RateLimit-Remaining`. On `429`: `Retry-After` in seconds.

### 14.2 Quota

- Accept: `INCR quota:{tenant}:{yyyy-mm}`. If the value is above the plan's `monthly_quota`, `DECR` it and return `429 QUOTA_EXCEEDED`.
- High priority: `INCR quota:{tenant}:{yyyy-mm}:high`. If above `high_priority_share * monthly_quota`, `DECR` it and store the notification as `NORMAL`.
- Every 30 s, the `usage-flush` lock holder adds the Redis counts to `usage_counters` with an upsert.
- **Recovery:** if Redis has no counter for the month, rebuild it with `SELECT count(*) FROM notifications WHERE tenant_id = :t AND created_at >= :month_start` before the first `INCR`. Postgres is the record of truth.

### 14.3 Key cache

- Stores only the tenant ID, key ID, and status, never the key.
- Revoke: delete `apikey:{hash}` at once, and write the status `REVOKED` in Postgres.
- A pod that missed the delete serves the old answer for at most 5 minutes (the TTL).

### 14.4 Circuit breaker

- `CLOSED`: sends allowed. A provider is opened when `fail / (ok + fail) > 0.5` with at least 20 calls in the last 60 seconds, or on a login error (`PROVIDER_AUTH`).
- `OPEN`: no sends. Set `openUntil = now + 60 s`.
- After `openUntil`: the first pod to set `state = HALF_OPEN` (conditional update, `WHERE state = 'OPEN'`) lets through one send. Success: `CLOSED`. Failure: `OPEN` again.
- While `OPEN`, a send is a **defer** (section 9.5), not a failure. Notifications wait in the queue.
- Resilience4j is used for timing only. Its own state is not used for decisions.

### 14.5 If Redis is down

- Key cache: fall back to Postgres lookups (slower, correct).
- Rate limits: each pod uses an in-memory bucket with one third of the normal limit.
- Quota: accept is allowed, and the count is rebuilt from Postgres when Redis returns.
- Provider bucket and circuit: in-memory, per pod.
- Alert fires at once: `notify_redis_unavailable`.

---

*Section 15 onward (provider adapters, routing, webhooks to clients, API, admin, retention, security, observability, failure map, build order, open items) is in the next part of this document.*

---

## 15. Configuration (`application.yml`)

Every number here can change without a code change. Secrets are not in this file (section 3).

```yaml
notify:
  claim:
    lease: 60s
    publish-grace: 2m
    deferral-cap: 50
  janitor:
    interval: 10s
    batch-size: 200
    sent-lookup-after: 1h
    sent-recheck-every: 24h
  outbox:
    soft-lock: 30s
    publish-confirm-timeout: 5s
    max-publish-attempts: 10
    retention-published: 1d
  priorities:
    HIGH:   { poll: 100ms, max-attempts: 3, unknown-wait: 10s,  give-up-after: 2m,  quota-share: 0.20, threads: 4, prefetch: 10 }
    NORMAL: { poll: 500ms, max-attempts: 5, unknown-wait: 60s,  give-up-after: 1h,  quota-share: 1.00, threads: 4, prefetch: 20 }
    LOW:    { poll: 2s,    max-attempts: 6, unknown-wait: 300s, give-up-after: 24h, quota-share: 1.00, threads: 2, prefetch: 20 }
  jitter: 0.25
  providers:
    connect-timeout: 2s
    read-timeout: 5s
    total-timeout: 8s
    circuit:
      failure-ratio: 0.5
      min-calls: 20
      window: 60s
      open-for: 60s
  rate-limit:
    fallback-factor-when-redis-down: 0.33
  keys:
    max-active-per-tenant: 3
    cache-ttl: 5m
    idempotency-ttl: 24h
  webhooks:
    timeout: 5s
    retry-schedule: [1m, 5m, 30m, 2h, 6h, 24h]
  retention:
    full-content: 30d
    metadata: 365d
    inbox-processed: 30d
    webhook-deliveries: 30d
  partitions:
    create-months-ahead: 2
    create-at-day: 25
```

---

## 16. Provider adapters

### 16.1 Contract

Every adapter implements this interface. It lives in `provider/`, and it must not import anything from `notification/`.

```java
public interface ProviderGateway {
    String providerId();                          // "sendgrid" or "twilio"
    Channel channel();
    boolean supportsLookup();
    SendOutcome send(SendRequest request);        // never throws for an expected failure
    Optional<DeliveryStatus> lookup(Tag tag, String providerMessageId); // empty if unknown
}

public record SendRequest(Tag tag, String to, String fromAddress, String subject,
                          String textBody, String htmlBody) {}
public record Tag(String notificationId, int attemptNo) {}

public sealed interface SendOutcome permits Accepted, Rejected, Throttled, NotSent, Unknown {}
public record Accepted(String providerMessageId) implements SendOutcome {}
public record Rejected(FailureReason reason, String detail, boolean isAuthProblem) implements SendOutcome {}
public record Throttled(Duration retryAfter) implements SendOutcome {}
public record NotSent(String cause) implements SendOutcome {}     // safe to retry now
public record Unknown(String cause) implements SendOutcome {}     // may or may not have been sent
```

### 16.2 HTTP result mapping

| What happened | Outcome |
| --- | --- |
| `2xx` with a message ID | `Accepted` |
| `400` or `422` (bad address, bad number) | `Rejected(INVALID_RECIPIENT, isAuthProblem=false)` |
| `401` or `403` | `Rejected(PROVIDER_REJECTED, isAuthProblem=true)` (the worker defers and opens the circuit) |
| `429` | `Throttled` with the `Retry-After` value (default 60 s if missing) |
| `5xx` | `Unknown` |
| Connect timeout, or connection refused before sending | `NotSent` |
| Read timeout, reset after the request was sent | `Unknown` |

All calls use the timeouts in section 15. One pooled `WebClient` per provider.

### 16.3 Tagging, so callbacks can find the attempt

- SendGrid: `custom_args` = `{"notification_id": ..., "attempt_no": ...}`. Events return these fields. The send response header X-Message-Id is the provider message ID. Event sg\_message\_id starts with the same value before its first dot, so store the part before the first dot and match on that (verify in phase 1).
- Twilio: the `StatusCallback` URL is `https://<our host>/v1/provider-callbacks/twilio?nid=<notification_id>&att=<attempt_no>`. Twilio signs the full URL, so the tag is protected.
- The provider message ID is stored from the send response, as the backup match.

### 16.3a Providers in the MVP

| Provider | Channel | Endpoint | Lookup support |
| --- | --- | --- | --- |
| SendGrid | EMAIL | `POST https://api.sendgrid.com/v3/mail/send` | Off by default. Turn on only with the paid Email Activity add-on (see section 29.2) |
| Twilio | SMS | `POST https://api.twilio.com/2010-04-01/Accounts/{sid}/Messages.json` | Yes: `GET .../2010-04-01/Accounts/{AccountSid}/Messages/{Sid}.json` (by SID only, which we store from the send response) |

The `providers` table row sets `supports_lookup` to match. The janitor reads that flag.

### 16.4 Suppression writes (from callbacks)

```sql
INSERT INTO suppressions (tenant_id, channel, recipient_hash, reason)
VALUES (:tenant, :channel, :recipient_hash, :reason)
ON CONFLICT DO NOTHING;
```

Reasons: `HARD_BOUNCE` (SendGrid bounce, not soft), `COMPLAINT` (spam report), `UNSUBSCRIBE`. Written in the same transaction as the callback's status change. The `recipient_hash` comes from the notification row, so the raw address is never needed.

### 16.5 Sender verification (domain checks)

`SenderService` calls the provider's sender-authentication API to create the domain and get the DNS records (SendGrid: POST /v3/whitelabel/domains to create it, then POST /v3/whitelabel/domains/{id}/validate to check it). A scheduled check (every 15 minutes, for `PENDING` rows, with `checked_at` older than 15 minutes) asks the provider whether the records are valid. On success: `VERIFIED`, `verified_at = now()`. On failure after 7 days: `FAILED`. SMS sender registration follows the Twilio and country rules. An SMS sender is `PENDING` until approved, and the shared sender is used until then.

---

## 17. Routing

Routing runs in the worker, after the pre-send checks (section 9.2). Its only output is an ordered list of provider IDs.

### 17.1 Steps

1. **Candidates:** the providers with `enabled = true` and the matching channel.
2. **Country filter:** SMS must have a country the provider supports (from the E.164 prefix). Email has no country filter.
3. **Health filter:** remove a provider whose circuit is `OPEN` (section 14.4), or whose 10-minute failure ratio is above 50 % with at least 20 calls.
4. **Score:** for each remaining provider: `score = cost_weight * cost_score + speed_weight * speed_score + quality_weight * quality_score`, with the weights from `routing_rules` for the channel and priority. Higher is better. The scores are stored in `providers`. Health changes come from Redis (`health:{provider}`).
5. **Result:** the sorted list. The first item is used. The rest are the backups for the next attempt.

If the list is empty: a defer with reason `NO_PROVIDER` (section 9.5).

### 17.2 Seed data (migration V1)

| Channel | Priority | Cost weight | Speed weight | Quality weight |
| --- | --- | --- | --- | --- |
| SMS | HIGH | 0.1 | 0.6 | 0.3 |
| SMS | NORMAL | 0.3 | 0.3 | 0.4 |
| SMS | LOW | 0.6 | 0.1 | 0.3 |
| EMAIL | HIGH | 0.1 | 0.6 | 0.3 |
| EMAIL | NORMAL | 0.3 | 0.3 | 0.4 |
| EMAIL | LOW | 0.6 | 0.1 | 0.3 |

At the MVP each channel has one real provider, so the score only orders one item. The rules are in place for the second provider.

### 17.3 Fallback order

A backup is used only after a clear error from the first provider (`Rejected` with a non-auth reason). A timeout or an `Unknown` never moves to a backup, because that could send the same message twice.

---

## 18. Client webhooks (us to client)

### 18.1 Event

```json
{
  "event_id": "evt_01HZ...",
  "type": "notification.delivered",
  "notification_id": "01HZX...",
  "status": "DELIVERED",
  "reason": null,
  "occurred_at": "2026-11-12T10:00:04Z"
}
```

Types: `notification.sent`, `notification.delivered`, `notification.failed`. Only `delivered` and `failed` are created by default. `sent` is created only if the endpoint asks for it. The payload never contains message content, recipient, or the OTP.

### 18.2 Request

- `POST` to the endpoint URL, `Content-Type: application/json`.
- `X-Notify-Event-Id`, `X-Notify-Timestamp` (Unix seconds), `X-Notify-Signature: sha256=<hex>`.
- The signature is HMAC-SHA256, with the endpoint's signing secret, over `timestamp + "." + body`.
- Timeout 5 seconds. Redirects are not followed.

### 18.3 Dispatcher

Polls `webhook_deliveries` with `status = 'PENDING' AND next_try_at <= now()`, batches of 100, `FOR UPDATE SKIP LOCKED`.

- Any `2xx`: `status = 'DELIVERED'`.
- Anything else (including timeout): `tries = tries + 1`, `last_error` set. If `tries` is still within the schedule, `next_try_at = now() + schedule[tries]` (1 min, 5 min, 30 min, 2 h, 6 h, 24 h). After the last one: `status = 'GAVE_UP'`.
- The client can always read the same status from the API, so a GAVE\_UP event is not data loss.

### 18.4 Endpoint rules

- The URL must be `https`. The host is resolved and checked before each request. Private, loopback, link-local, and cloud-metadata addresses are rejected (SSRF protection, section 22).
- The signing secret is shown once, when the endpoint is created.

---

## 19. API contract

All `/v1` client endpoints need `Authorization: Bearer <key>`. Responses are JSON. Every response has `X-Request-Id`.

### 19.1 `POST /v1/notifications`

Headers: `Idempotency-Key` (required, 1 to 255 printable characters).

Request:

```json
{
  "channel": "SMS",
  "to": "+919876543210",
  "priority": "HIGH",
  "template": "otp-login",
  "version": 3,
  "variables": { "otp": "482913" },
  "sender": "YOUCOM"
}
```

`version` and `sender` are optional. `priority` defaults to `NORMAL`. Sensitivity comes from the template (`templates.sensitive`), not the request.

Response `202`:

```json
{ "id": "01HZXQ3V8K2M5N7P9R1S3T5V7W", "status": "QUEUED", "priority": "HIGH" }
```

`priority` is shown as `NORMAL` if the high-priority share was used up (section 7.1, step 9).

**Shape checks (done in the API, section 7.1 step 3):**

| Field | Rule |
| --- | --- |
| `channel` | `EMAIL`, `SMS`, or `PUSH`. Must be in the plan's channels. |
| `to` | Email format for `EMAIL`. E.164, `+` and 8 to 15 digits, for `SMS`. |
| `priority` | `HIGH`, `NORMAL`, or `LOW`. |
| `template` | Non-empty. Must exist for this tenant. |
| `version` | Optional integer. Must be a published version of that template. |
| `variables` | Object. Values are strings. Length at most 1,000 characters each. |
| `sender` | Optional. Must be `VERIFIED` for this tenant and channel. |
| Request body | At most 64 KB. |

### 19.2 Other endpoints

| Method and path | What it does | Success |
| --- | --- | --- |
| `GET /v1/notifications/{id}` | Status, reason, and the attempt list (provider, status, times, no content) | `200` |
| `POST /v1/notifications/{id}/cancel` | Cancel while `QUEUED` (section 12) | `200` or `409 NOT_CANCELLABLE` |
| `POST /v1/templates` | Create a template and its draft version 1. Body: name, channel, sensitive, subject, text\_body, html\_body. | `201` |
| `POST /v1/templates/{name}/versions` | Create a new draft version. | `201` |
| `POST /v1/templates/{name}/versions/{n}/publish` | Publish a draft. It is frozen after this. Optional `live: true` moves the live pointer to it. | `200` |
| `PUT /v1/templates/{name}/live` | Point the live version at a published version (rollback). | `200` |
| `POST /v1/senders` | Request a sender identity (domain for EMAIL, sender name for SMS). Returns the DNS records. | `201` |
| `GET /v1/senders/{id}` | Status, DNS records, `checked_at`. | `200` |
| `POST /v1/webhooks` | Register an endpoint: URL, events. Returns the signing secret once. | `201` |
| `DELETE /v1/webhooks/{id}` | Disable the endpoint. | `204` |
| `POST /v1/keys` | Create an API key. Returns the full key once. Refused above `max-active-per-tenant`. | `201` |
| `POST /v1/keys/{id}/revoke` | Revoke a key. Deletes its cache entry. | `200` |

### 19.3 Errors

```json
{
  "error": {
    "code": "TEMPLATE_VARIABLE_MISSING",
    "message": "Template otp-login needs variable otp.",
    "request_id": "req_01HZ...",
    "details": [ { "field": "variables.otp", "issue": "missing" } ]
  }
}
```

| HTTP | Codes |
| --- | --- |
| `400` | `VALIDATION_FAILED`, `TEMPLATE_VARIABLE_MISSING`, `TEMPLATE_RENDER_ERROR`, `SENDER_NOT_VERIFIED`, `TEMPLATE_NOT_FOUND` |
| `401` | `UNAUTHORIZED` |
| `403` | `FORBIDDEN_PLAN`, `TENANT_SUSPENDED` |
| `404` | `NOT_FOUND` |
| `409` | `IDEMPOTENCY_CONFLICT`, `NOT_CANCELLABLE` |
| `422` | `RECIPIENT_SUPPRESSED` |
| `429` | `RATE_LIMITED`, `QUOTA_EXCEEDED` (with `Retry-After` when known) |
| `503` | `UNAVAILABLE` (Postgres or RabbitMQ is down; the client retries with the same key) |

---

*Sections 20 onward (admin API, retention and partitions, encryption, observability, failure map, testing, build order, open items, changes) are in the next part.*

---

## 20. Admin API (internal)

Used to create the first tenants and keys (no dashboard in the MVP). Not exposed on the public ingress. Protected by `Authorization: Bearer ${NOTIFY_ADMIN_TOKEN}` (constant-time comparison).

| Method and path | What it does |
| --- | --- |
| `POST /admin/tenants` | Body: `name`, `plan_id`. Creates a tenant with status `ACTIVE`. |
| `POST /admin/tenants/{id}/keys` | Creates an API key. Returns the full key once. |
| `POST /admin/tenants/{id}/suspend` | Sets `SUSPENDED`. Deferred and new work for the tenant stops at the pre-send checks and at accept. |
| `POST /admin/tenants/{id}/resume` | Sets `ACTIVE`. |
| `POST /admin/suppressions` | Adds a suppression by hand (reason `MANUAL`). |
| `POST /admin/dlq/replay` | Moves messages from `notif.dlq` back to their priority queue. Body: `limit`. Used after a bug fix. |

Every admin call is written to an audit log (stdout, JSON, with the admin action and target ID).

---

## 21. Retention and partitions

### 21.1 What is kept, and for how long

| Data | Kept | Then |
| --- | --- | --- |
| Notification content (`content_enc`), not sensitive | 30 days after `final_at` | Wiped by Action E (section 11.5) |
| Notification content, sensitive (OTP) | Until `final_at` | Wiped at `final_at` (sections 9.2, 10.2, 11.2) |
| Notification metadata | 365 days | Partition dropped |
| Attempts | 365 days | Deleted by `created_at` |
| Outbox, published | 1 day | Deleted (Action E) |
| Inbox, processed | 30 days | Deleted |
| Idempotency keys | 24 hours | Deleted |
| Webhook deliveries | 30 days | Deleted |
| Usage counters | Forever | Kept |
| Suppressions | Until removed | Kept |

For sensitive messages, the masked copy stays with the metadata: the content is replaced by the template name and masked values (`"otp": "******"`).

### 21.2 Partitions

- Migration V1 creates the partitions for the current month and next month, and a `DEFAULT` partition.
- `PartitionJob` runs on day 25 of each month (and once at startup). It creates the partitions for the months ahead set in config (`create-months-ahead`), using `CREATE TABLE notifications_yyyy_mm PARTITION OF notifications FOR VALUES FROM ('yyyy-mm-01') TO ('next-month-01');`.
- An alert fires if the `DEFAULT` partition has any rows. Those rows are moved to the right partition by hand.
- Dropping a partition: `DROP TABLE notifications_yyyy_mm;` only after it is older than the retention period and the job has checked that no row is open (`status` not final).

### 21.3 Cleanup

All cleanup jobs run on every pod, in batches, using `FOR UPDATE SKIP LOCKED`, and are safe to run twice:

- `DELETE FROM idempotency_keys WHERE expires_at < now()`
- `DELETE FROM inbox_events WHERE processed_at < now() - interval '30 days'`
- `DELETE FROM webhook_deliveries WHERE status <> 'PENDING' AND created_at < now() - interval '30 days'`
- `DELETE FROM attempts WHERE created_at < now() - interval '365 days'`

---

## 22. Encryption, hashing, and personal data

### 22.1 Field encryption

- Algorithm: AES-256-GCM, JDK `javax.crypto`.
- Stored format: 1 byte key version, 12 bytes random nonce, then the ciphertext and 16-byte tag. Store the whole thing as `bytea`.
- Keys: `NOTIFY_ENC_KEY_ID` (current) and `NOTIFY_ENC_KEY` from the environment. Older keys are listed as `NOTIFY_ENC_KEY_<id>`. Decrypt with the key named in the first byte.
- Rotation: add the new key, set it as current, and run the re-encrypt job (reads rows with an old key version, writes them back with the new one). Remove the old key only after the job finishes.
- Encrypted fields: `recipient_enc`, `content_enc`, `signing_secret_enc`, `credentials` (none in DB in MVP).

### 22.2 Hashes and masks

- `recipient_hash` = HMAC-SHA256 with `NOTIFY_KEY_HMAC_SECRET` over the normalised recipient (email lowercased and trimmed; SMS in E.164). Used for suppression lookups. It cannot be reversed.
- `recipient_masked`: email `p***@example.com`; phone `+91******3210` (keeps the country code and last 4 digits).

### 22.3 Personal data

- Logs and metrics never contain the full recipient, the content, or the variables.
- Delete on request (admin or client action, later): delete `recipient_enc` and content for matching `recipient_hash`, keep the masked copy and metadata, and add the hash to suppressions.

### 22.4 Security checklist (implementation requirements)

- HTTPS everywhere. Plain HTTP is refused at the ingress.
- API keys: 32 random bytes, base64url, prefixed `ntf_live_` or `ntf_test_`. Stored only as SHA-256. Compared in constant time.
- Provider callbacks: signature checked before anything is read. Missing or wrong signature: `403`.
- Client webhook URLs: HTTPS only. The host is resolved and checked: reject loopback, private (RFC 1918 and ULA), link-local, and metadata addresses (169.254.169.254 and similar). No redirects. Timeouts set (section 18.3).
- Templates: jmustache only, with HTML escaping for the HTML body. No code evaluation, no lambdas from client input.
- Row Level Security on tenant tables as a second layer. The application sets `app.tenant_id` per transaction.
- Rate limit on sign-up and login pages (when the dashboard exists).
- Secrets only from environment or a secret manager. Never in git, never in the database (except encrypted values).
- Dependencies scanned in CI. Java and Spring versions kept on a supported release.

---

## 23. Observability

### 23.1 Metrics (Micrometer, Prometheus)

**Implemented delivery telemetry:** `nudge_outbox_oldest_ready_seconds` (by priority), `nudge_webhook_oldest_due_seconds`, `nudge_backlog_sample_timestamp_seconds`, `nudge_queue_lag_seconds`, `nudge_provider_call_seconds` (by provider and outcome), and `nudge_delivery_unresolved_total`. Backlog samples use PostgreSQL time and exclude work not yet due. Queue lag measures publish-to-first-consumption for timestamped messages.

**Initial SLO targets:** 99% of observed acceptance transitions within 30 seconds, and 99% of observed confirmation transitions within five minutes. The acceptance timer starts at Nudge acceptance; the confirmation timer starts at known provider acceptance and ends at callback receipt. Report unresolved outcomes separately: the latency histograms do not measure messages without a confirmed transition. Alert thresholds are in `deploy/prometheus/alerts.yml`; the remaining metrics below are design targets.

| Metric | Labels | Alert when |
| --- | --- | --- |
| `notify_accepted_total` | priority, channel | Trend only |
| `notify_outbox_oldest_ready_seconds` | priority | Over 30 s |
| `notify_queue_depth` | queue | Growing for 5 min |
| `notify_dlq_depth` | none | Above 0 |
| `notify_attempts_total` | provider, outcome | Failure ratio above 5 % for 5 min |
| `notify_deferrals_total` | provider, reason | Sudden rise |
| `notify_unknown_outcomes_total` | provider | Above 1 % of sends |
| `notify_provider_latency_seconds` | provider | p99 above 3 s |
| `notify_janitor_actions_total` | action, result | Sudden spike |
| `notify_callbacks_total` | source, result | Inbox unprocessed for over 5 min |
| `notify_circuit_state` | provider | Open for more than 2 min |
| `notify_redis_unavailable` | none | Any |
| `notify_default_partition_rows` | none | Any |
| `notify_webhook_gave_up_total` | none | Trend |

### 23.2 Logs

JSON, one line per event. Fields: `timestamp`, `level`, `requestId`, `tenantId`, `notificationId`, `attemptNo`, `provider`, `event`. Never the message content, the variables, or the full recipient.

### 23.3 Tracing

OpenTelemetry. One trace starts at the API request and continues through the outbox row, the queue message (trace header in message properties), the worker, and the provider call. The trace ID is saved on the attempt row (`trace_id` column, add in V1 if you want it).

---

## 24. Failure map

What happens when each part fails. Details are in the sections named.

| Failure | What happens | Section |
| --- | --- | --- |
| Client never gets `202` | Retry with the same key returns the same ID | 7.2 |
| API pod crashes after commit | Outbox row is published by another pod | 8 |
| Publisher confirm lost | Duplicate message; the claim makes the second copy a no-op | 8, 9.1 |
| Worker dies after claim | Action A returns the job to QUEUED (attempt refunded) | 11.1 |
| Worker dies after `SENDING`, before the call | Action B, after `stuck_after`, retries | 11.2 |
| Provider accepted, worker crashed before saving | Callback settles it, or Action B looks it up, or one retry (rare duplicate) | 10, 11.2 |
| Provider times out | `Unknown`: the job waits for the janitor, no immediate retry | 9.4, 11.2 |
| No callback ever | Stays `SENT`; lookup if supported | 11.4 |
| Callback arrives before our save | Unmatched event waits and is retried | 10.2 |
| Callback lost before inbox save | No `2xx`, so the provider resends | 10.1 |
| Throttled by provider | Deferral, no attempt counted | 9.5 |
| Provider login error | Deferral, circuit opens, alert | 9.4, 14.4 |
| Redis down | Fallback limits, quota rebuilt later | 14.5 |
| Postgres down | API returns `503`; workers stop claiming and do not ack | 19.3 |
| RabbitMQ down | Outbox keeps rows `NEW`; API still accepts | 8 |
| Client webhook down | Retry schedule, then GAVE\_UP; the client can poll | 18.3 |
| Two janitors or two publishers | Conditional updates and `SKIP LOCKED` | 8, 11 |
| Bad template update | Published versions are immutable; roll back the live pointer | 19.2 |
| Bad code deploy that loops | Queue depth alert; the janitor and deferral cap stop endless loops | 13, 11, 9.5 |

---

## 25. Testing

Every item in the HLD test table (section 16 of the HLD) is an automated test. Tests use Testcontainers (real Postgres, Redis, RabbitMQ) and WireMock for providers.

**State-change tests (run on every commit):**

- Each SQL statement in sections 7 to 12, run twice from two threads. Exactly one of the two changes a row.
- A forward-only check: a late `SENT` event after `DELIVERED` changes nothing.
- A deferral refunds `attempts` and bumps `deferrals`.
- Cancel while `QUEUED` works. Cancel while `CLAIMED` returns `409`.

**Crash tests:**

- Kill the worker after the claim: the job is back in QUEUED after 60 s, sent once.
- Kill the worker after `SENDING`, before the call: retried after the wait, sent once.
- Provider accepted, worker killed before saving: the callback settles it, no retry.

**Janitor tests:** a `Clock` is injected. Advance time past leases, waits, and give-up times, then run the janitor on two pods at once. Each row changes once.

**Provider adapter tests:** WireMock returns each row of the table in section 16.2. Assert the `SendOutcome` returned.

**Callback tests:** duplicate event, out-of-order event, unmatched event, bad signature.

**API tests:** each error code in section 19.3 has a test. Same key with the same body returns the same ID. Same key with a different body returns `409`.

**Load test (before launch):** 500 accepted per second for 10 minutes. Check outbox lag stays under 30 s, accepted work is accounted for, and injected provider timeouts do not cause automatic resends.

---

## 26. Build order (for the implementer)

Do the phases in order. Each phase ends with its "done when" check. The MVP is phases 0 to 5, plus phase 8 (the minimal dashboard, section 34).

| Phase | Build | Done when |
| --- | --- | --- |
| 0 Setup | Gradle project, Docker Compose (Postgres, Redis, RabbitMQ, Nginx with two API containers), Flyway, health checks, CI | `docker compose up` starts everything, `/actuator/health` is green |
| 1 Walking skeleton | Schema (section 5), `POST /v1/notifications` for EMAIL only, outbox poller, one worker, SendGrid adapter, status by `GET`, no auth yet | One real email is sent through the whole path, and its status shows SENT |
| 2 Tenants and keys | Admin API (section 20), API key filter (section 7.1, step 1), key cache, rate limit (section 14.1), quota (section 14.2), `tenant_id` on every query | Two test tenants cannot see each other, and the limits work |
| 3 Reliability | Full state machine (sections 9 to 12), janitor (section 11), deferrals, inbox and callbacks (section 10), `stuck_after`, cancel, notif.dlq | Kill a worker at each step (after claim, before call, after call): no lost message, no double send beyond the rare case |
| 4 SMS and routing | Twilio adapter, SMS with E.164 and country check, routing (section 17), circuit breaker (14.4), provider bucket | Turning off one provider sends traffic to the other (with a second fake provider in tests) |
| 5 Status and webhooks | Callback event map (10.3), client webhooks (section 18), webhook endpoints API | A client gets a signed `delivered` event, and a signature check passes |
| 6 Templates | Templates, versions, publish, live pointer, rendering at accept (section 7.1 step 8) | Publish v1 and v2, and each message shows the version it used |
| 7 Sender identity | Sender API, domain verification (16.5), SMS sender status | A test domain is verified, and an email goes out from it |
| 8 Dashboard | Minimal dashboard (section 34) | A tenant can create keys and see status |
| 9 Polish | Metrics and alerts (23), retention jobs (21), partition job, re-encrypt job, docs | Alerts fire in a staged failure, retention runs on test data |

**Rule for the implementer:** write the state-change tests (section 25) before the code in sections 7 to 12. Use the SQL in this document as written.

---

## 27. Open items

Each item says whether it blocks the MVP, and the default to use until it is decided.

| # | Item | Blocks | Default |
| --- | --- | --- | --- |
| 1 | Does SendGrid support looking up a message by our tag or ID? | No | Lookup is off for SendGrid (`supports_lookup = false`). Rely on the callbacks. |
| 2 | Exact Twilio message-fetch path and the fields returned | No | Use `GET /2010-04-01/Accounts/{AccountSid}/Messages/{Sid}.json`, check in Twilio docs during phase 4. |
| 3 | SendGrid domain-authentication API calls and response fields | Phase 7 | Use the v3 domain authentication endpoints; confirm when building phase 7. |
| 4 | Second provider per channel | No | None at MVP. The routing and adapter contract already allow it. |
| 5 | Quota timezone | No | UTC month. |
| 6 | Dashboard reads from primary or replica | No (phase 8) | Primary until load says otherwise. |
| 7 | Whether clients can list their suppressions | No | No endpoint at MVP; manual removal through admin API. |
| 8 | Sensitive: template only, or request can also set it | No | Template only (decided in this draft). |
| 9 | Push notifications: provider and client credentials | No (later) | Not in the MVP. |
| 10 | Dead-letter queue: automatic or manual replay | No | Manual replay with the admin endpoint. |

---

## 28. Changes from the first LLD draft and the HLD

1. **Notification status `CLAIMED` and the lease** are described in full (9.1, 11.1).
2. **Attempt status `DEFERRED` and `ABANDONED`** added. Deferrals do not count as tries (9.5).
3. **`stuck_after` column** replaces the separate timers. One partial index drives the janitor.
4. **Content rendered at accept** and stored encrypted. Workers never render. Sensitive content is wiped at the final status, non-sensitive content after 30 days (21.1). Steps 9.2, 10.2, and 11.2 wipe content only when the message is sensitive, as 21.1 says. Where those steps say "wipe content", read it this way.
5. **Provider evidence wins** is in the callback processor (10.2 step 4) and the janitor (11.2).
6. **Retry happens in one place** (the outbox and janitor). The worker never retries inside itself.
7. **Circuit breaker state in Redis** (14.4). Resilience4j is used for timing only.
8. **Routing** has defined steps and seed weights (17).
9. **Admin API** added for bootstrapping (20).
10. **Build order and done-when checks** added (26).
11. **Open items** are marked as blocking or not (27).

---

*End of LLD Version 2. Read section 0 first.*

---

## 29. Provider wire formats and facts (checked against provider docs)

### 29.1 Twilio (SMS)

- **Send:** `POST https://api.twilio.com/2010-04-01/Accounts/{AccountSid}/Messages.json`, form-encoded, with `To`, `From`, `Body`, and `StatusCallback` (our callback URL with the tag, section 16.3). Auth: HTTP Basic with the Account SID and Auth Token.
- **Success:** `201` JSON. Use `sid` as the provider message ID. `status` is `queued`, `accepted`, or `sending` at this point.
- **Fetch one message:** `GET /2010-04-01/Accounts/{AccountSid}/Messages/{Sid}.json`. Used by janitor actions B and D, only when `supports_lookup` is true, and only with a SID we already have.
- **Lookup limit:** Twilio can fetch by SID only. If the response was lost, Nudge waits for a verified callback and finalizes an unresolved attempt without resending (section 11.2).
- **Error codes to map** (confirm the full list in phase 4): `21211` invalid `To` number, mapped to `Rejected(INVALID_RECIPIENT)`. `21610` recipient unsubscribed, mapped to `Rejected` plus a suppression row (`UNSUBSCRIBE`). `20003` authentication failed, mapped to `Rejected(isAuthProblem=true)`. `20429` too many requests, mapped to `Throttled(60 s)`.
- **Signature:** `X-Twilio-Signature`, HMAC-SHA1 over the full callback URL plus the sorted POST parameters, keyed with the Auth Token. Compare in constant time.

### 29.2 SendGrid (email)

- **Send:** `POST https://api.sendgrid.com/v3/mail/send`, JSON. Shape: `personalizations[0].to` (array with the recipient), `personalizations[0].custom_args` (`notification_id` and `attempt_no`, both as strings), `from` (the shared sender or a verified sender), `subject`, and `content` (an array with `text/plain`, plus `text/html` when there is an HTML body). Auth: `Authorization: Bearer <SENDGRID_API_KEY>`.
- **Success:** `202` with an empty body. The message ID is in the `X-Message-Id` response header.
- **Errors:** `400` (bad request, invalid address) maps to `Rejected(INVALID_RECIPIENT)`. `401` or `403` maps to `Rejected(isAuthProblem=true)`. `413` (too large) maps to `Rejected(PROVIDER_REJECTED)`. `429` maps to `Throttled` (use `Retry-After` if present, else 60 s). `5xx` maps to `Unknown`.
- **Callbacks:** the signed event webhook. Signature headers are `X-Twilio-Email-Event-Webhook-Signature` and `X-Twilio-Email-Event-Webhook-Timestamp`, verified with the public key (ECDSA). Verify in phase 5 with a real test event.
- **Status lookup:** the Email Activity API (`GET /v3/messages?query=...`) needs the paid 30-day history add-on. It is off by default (`supports_lookup = false`). Turn it on only after buying the add-on.

### 29.3 SendGrid sender authentication (phase 7)

- Create: `POST /v3/whitelabel/domains` with `domain`, `subdomain`, and `automatic_security`. The response has the DNS records and the domain `id`. Store the `id` in `sender_identities.provider_ref`.
- Check: `POST /v3/whitelabel/domains/{id}/validate`. The response has `valid` (boolean) and `validation_results`. `valid = true` sets the sender to `VERIFIED`.
- Limit: 3,000 authenticated domains per user. Not a concern for the MVP.

---

## 30. Runtime behaviour

### 30.1 Startup order

1. Run Flyway migrations (V1 and later). If this fails, the process stops.
2. Run the seed (section 32.2). It is idempotent and uses upserts.
3. Run `PartitionJob` once (creates partitions for the months ahead).
4. Declare the RabbitMQ topology (section 13.2). Declaring is idempotent.
5. Check Redis. If Redis is down, start anyway, in fallback mode (section 14.5).
6. Start HTTP. API pods also start the outbox poller, janitor, and inbox processor. Worker pods start the listeners.

### 30.2 Shutdown

On SIGTERM:

1. Readiness goes to DOWN, so the load balancer stops sending traffic.
2. Listeners stop taking new messages.
3. In-flight sends get up to 30 seconds to finish and record their outcome.
4. Anything still unacked is redelivered by RabbitMQ to another pod. The claim makes that safe (section 9.1).

### 30.3 Errors inside a worker

- **Unparseable message:** reject without requeue. It goes to `notif.dlq` at once.
- **Unexpected exception** (for example, a database error): do not ack. RabbitMQ redelivers. Each queue has `x-delivery-limit = 5`. After that, the message goes to `notif.dlq`. The notification stays `QUEUED` or `CLAIMED`, so the janitor (actions A and C) still handles it.
- **DLQ replay:** the admin endpoint (section 20) republishes DLQ messages to their priority queue. A replayed message goes through the normal claim, so nothing is sent twice.

### 30.4 Clock

Every state timer uses the Postgres `now()` function, so all pods agree and there is no clock skew. Tests do not mock time. They set timestamps into the past with SQL (for example, `UPDATE notifications SET stuck_after = now() - interval '1 second'`) and then run the janitor.

### 30.5 Template rendering

- `text_body` and SMS bodies: HTML escaping **off**.
- `html_body`: HTML escaping **on**.
- Missing variables are caught before rendering, by comparing the names in the version's `variables` list with the request's `variables`. Do not rely on the template library for this check.
- Variable values are plain strings, at most 1,000 characters each.

### 30.6 SMS length

The rendered SMS body must be at most 1,600 characters. Longer is `400 VALIDATION_FAILED`. This overrides section 19.1 if they differ. Segment counting is not done in the MVP.

### 30.7 Health endpoints

- `/actuator/health/liveness`: UP while the process runs.
- `/actuator/health/readiness`: DOWN when Postgres or RabbitMQ is unreachable, or during shutdown (30.2).

### 30.8 Local development

- `docker compose` runs Postgres 16, Redis 7, RabbitMQ 3.13 (management image), and two API containers behind Nginx.
- Provider callbacks need a public URL. Use a tunnel (for example ngrok) during development.
- A `fake` Spring profile replaces both provider adapters with a WireMock server, so developers can run the whole flow with no real accounts.
- Tests use Testcontainers and the same compose images.

---

## 31. Response shapes

**`GET /v1/notifications/{id}` (200):**

```json
{
  "id": "01HZXQ3V8K2M5N7P9R1S3T5V7W",
  "status": "DELIVERED",
  "status_reason": null,
  "channel": "SMS",
  "priority": "HIGH",
  "sensitive": true,
  "recipient_masked": "+91******3210",
  "template": { "name": "otp-login", "version": 3 },
  "created_at": "2026-11-12T10:00:00Z",
  "updated_at": "2026-11-12T10:00:04Z",
  "final_at": "2026-11-12T10:00:04Z",
  "attempts": [
    { "attempt_no": 1, "provider": "twilio", "status": "DELIVERED", "provider_message_id": "SMxxxx", "error_code": null, "created_at": "2026-11-12T10:00:00Z" }
  ]
}
```

No message content and no full recipient are ever returned.

**`POST /v1/templates` (201):** `{ "name": "otp-login", "version": 1, "status": "DRAFT" }`

**`POST /v1/webhooks` (201):** `{ "id": "...", "url": "https://...", "events": ["notification.delivered", "notification.failed"], "signing_secret": "whsec_..." }`. The secret is shown only here.

**`POST /v1/keys` (201):** `{ "id": "...", "key": "ntf_live_...", "prefix": "ntf_live_9f8a" }`. The full key is shown only here.

**`GET /v1/senders/{id}` (200):** `{ "id": "...", "channel": "EMAIL", "value": "you.com", "status": "PENDING", "dns_records": [ ... ], "checked_at": "..." }`

**`409 NOT_CANCELLABLE`:** `{ "error": { "code": "NOT_CANCELLABLE", "message": "Notification is already SENDING.", "request_id": "...", "details": [ { "field": "status", "issue": "SENDING" } ] } }`

---

## 32. Schema additions and seed data (apply in migration V1)

### 32.1 Schema additions

- `sender_identities`: add `provider_ref text` (the SendGrid domain ID, or the Twilio sender ID).
- `webhook_endpoints`: add `events text[] NOT NULL` (for example `{notification.delivered,notification.failed}`). Without it, the dispatcher cannot filter.

### 32.2 Seed rows (idempotent)

- Plans: `STARTER` (100 per minute, 1,000 per month, high share 0.20, channels EMAIL and SMS, 3 keys) and `PRO` (1,000 per minute, 100,000 per month, high share 0.20, channels EMAIL and SMS, 5 keys).
- Providers: `sendgrid` (EMAIL, `supports_lookup = false`) and `twilio` (SMS, `supports_lookup = true`). Scores are placeholders until measured.
- Routing rules: the rows in section 17.2.
- Shared senders come from config, not the database: `EMAIL_FROM` (for example `noreply@yourdomain`, which must be verified in SendGrid before first use) and `SMS_FROM` (a Twilio number).

---

## 33. MVP acceptance checklist

The MVP is done when every line below is true, tested on the compose stack:

- [ ] A tenant created through the admin API can create a key, and that key can send one EMAIL and one SMS.
- [ ] Both sends show `SENT`, then `DELIVERED` after the provider callback. (Use the fake profile where real callbacks are not available.)
- [ ] Sending the same request twice with the same `Idempotency-Key` returns the same ID, and only one message is sent.
- [ ] The same key with a different body returns `409`.
- [ ] A missing template variable returns `400` and queues nothing.
- [ ] Going over the rate limit returns `429` with `Retry-After`. Going over the monthly quota returns `429 QUOTA_EXCEEDED`.
- [ ] Killing a worker after the claim: the job is sent once, after the lease.
- [ ] Killing a worker after `SENDING`, before the call: the job is sent once, after the wait.
- [ ] A signed `notification.delivered` event reaches a test endpoint, and its signature verifies.
- [ ] A hard bounce adds a suppression row, and the next send to that address returns `422`.
- [ ] A suspended tenant gets `403` on new requests, and its queued work fails with `TENANT_SUSPENDED`.
- [ ] A sensitive (OTP) message has no content after it reaches a final status.
- [ ] Both health endpoints respond, and stopping RabbitMQ turns readiness to DOWN.

---

*End of the LLD additions (sections 29 to 33). Section 0 explains the reading order.*

---

## 34. Minimal dashboard (MVP, phase 8). The frontend is React: see section 35, which replaces 34.2 and 34.4

### 34.1 What the tenant owner can do

- Sign in and sign out.
- See the overview: messages accepted today, delivered share over 7 days, deferred and failed counts today, and monthly quota used.
- Find messages (filter by status and channel) and open one to see its status, reason, and attempts.
- Send a test message from a form.
- Create and revoke API keys (a key is shown once).
- Create templates, add versions, publish them, and point the live version at one.
- Add and disable webhook endpoints (the secret is shown once).
- Add sender identities, copy the DNS records, and check verification.
- See suppressions and remove them. Check whether an address is suppressed.

**Not in the MVP:** billing, team invitations, password reset by email (an admin resets it), charts, scheduled sends, campaigns, and dark-mode switch (it follows the operating system).

### 34.2 Stack

- Spring MVC with Thymeleaf templates in `src/main/resources/templates/app/`. Server-rendered, no JavaScript build step, no npm.
- Spring Security form login for `/app/**`, with CSRF protection on (default).
- Spring Session with Redis for the login session.
- One stylesheet, `static/app.css`, under about 300 lines, using CSS variables.
- Vanilla JavaScript only, in one file `static/app.js`, for three things: copy buttons, and polling the status endpoint on the message detail page every 3 seconds until the status is final, then stop.
- The dashboard calls the same service classes as the API (`AcceptService`, `KeyService`, `TemplateService`, `WebhookService`, `SenderService`, `SuppressionService`). It does not call its own HTTP API.

### 34.3 Schema: users

```sql
CREATE TABLE users (
  id             uuid PRIMARY KEY,
  tenant_id      uuid NOT NULL REFERENCES tenants(id),
  email          text NOT NULL UNIQUE,                    -- stored lowercased and trimmed
  password_hash  text NOT NULL,                           -- Argon2id, see 34.5
  role           text NOT NULL CHECK (role IN ('OWNER')), -- MVP: one owner per tenant
  created_at     timestamptz NOT NULL DEFAULT now(),
  last_login_at  timestamptz
);
```

This table replaces the `users` reference in section 32.1. It goes in migration V1. Login sessions live in Redis (Spring Session), not in Postgres.

### 34.4 Routes and screens

| Route | Screen | What it shows | Actions |
| --- | --- | --- | --- |
| `GET /app/login` | Sign in | Email, password | `POST /app/login` |
| `POST /app/logout` | none | none | Ends the session |
| `GET /app` | Overview | Accepted today, delivered share over 7 days, deferred now, failed today, quota used this month (a bar), the last 5 failures | Links to messages |
| `GET /app/messages` | Messages | Table: time, channel, masked recipient, template, status, priority. Filters: status, channel. Cursor paging, 50 per page, newest first. | Open a message |
| `GET /app/messages/{id}` | Message | Status and reason, status steps (accepted, queued, sending, sent, delivered or failed), attempts table (provider, status, provider message ID, error code, time), template name and version, masked recipient. **No message content, no full recipient, no variable values.** | Refreshes itself while the status is not final |
| `GET /app/messages/{id}/status` | JSON for the poll | Status, `final` flag, attempts | none |
| `GET /app/send` | Send a test | Form: channel, to, template, version (optional), one field per variable of the live version, priority, sender (optional) | `POST /app/send` |
| `POST /app/send` | none | none | Calls `AcceptService`. The form carries a hidden `Idempotency-Key` created when the form is shown, so a double click creates one message. Shows the message link. |
| `GET /app/keys` | API keys | Prefix, created, last used, status | Create, revoke |
| `POST /app/keys` | none | Shows the new key once, in a copy box | Creates the key |
| `POST /app/keys/{id}/revoke` | none | none | Revokes (asks for confirmation first) |
| `GET /app/templates` | Templates | Name, channel, live version, sensitive flag | New template |
| `GET /app/templates/new`, `POST /app/templates` | New template | Name, channel, sensitive flag, subject, text, HTML | Creates version 1 as a draft |
| `GET /app/templates/{name}` | Template | Live version, all versions with status, editor for the newest draft, variables found in the body (automatic from `{{name}}` tags) | Save draft, publish, set live |
| `POST /app/templates/{name}/versions` | none | none | New draft from the latest published version |
| `POST /app/templates/{name}/versions/{n}/publish` | none | none | Publishes; a published version is frozen |
| `POST /app/templates/{name}/live` | none | none | Points the live version at `n` (rollback) |
| `GET /app/webhooks` | Webhooks | URL, events, status | Add, disable |
| `POST /app/webhooks` | none | Shows the secret once | Creates the endpoint |
| `POST /app/webhooks/{id}/disable` | none | none | Disables |
| `GET /app/senders` | Senders | Value, channel, status | Add |
| `POST /app/senders` | none | none | Creates the sender, calls the provider (section 16.5) |
| `GET /app/senders/{id}` | Sender | DNS records in a copy box, status, last check time | Check now (`POST /app/senders/{id}/verify`) |
| `GET /app/suppressions` | Suppressions | Channel, reason, added time. The address is hashed, so the list shows a short hash prefix. | Remove (`POST /app/suppressions/{hash}/remove`) |
| `GET /app/suppressions/check` | Check an address | One field. The app hashes it and says whether it is suppressed for each channel. | none |

The current tenant's name and plan appear in the header. A suspended tenant sees a banner, and the send form is disabled.

### 34.5 Login and session rules

- Passwords: Argon2id through Spring Security's `Argon2PasswordEncoder`, with its default settings. Minimum length 12 characters.
- Session cookie: `HttpOnly`, `Secure`, `SameSite=Lax`. Idle timeout 8 hours.
- Lockout: after 5 failed sign-ins for the same email within 15 minutes, the email is blocked for 15 minutes. Redis key `login-fail:{sha256 of email}`, expiry 15 minutes. The message is always "Email or password is not right", so the screen never shows whether an email exists.
- Every page reads the tenant from the session. Every query filters on that tenant. A message ID from another tenant returns `404`, not `403`.
- Users are created and password-reset only by the admin API: `POST /admin/tenants/{id}/users` (email, password) and `POST /admin/users/{id}/password`. The admin token is the one in section 3.

### 34.6 Design system

**Colours (light):** page `#FAFAF9`, surface `#FFFFFF`, border `#E7E5E4`, text `#1C1917`, muted text `#78716C`, primary button `#1C1917` with white text, focus ring `#6366F1`.

**Colours (dark, from the system setting):** page `#0C0A09`, surface `#1C1917`, border `#292524`, text `#FAFAF9`, muted `#A8A29E`. Primary button inverts to light.

**Status pills** (text and colour, never colour alone):

| Status | Text on background |
| --- | --- |
| DELIVERED | `#166534` on `#DCFCE7` |
| SENT | `#1E40AF` on `#DBEAFE` |
| QUEUED, CLAIMED, SENDING | `#92400E` on `#FEF3C7` |
| FAILED | `#991B1B` on `#FEE2E2` |
| CANCELLED | `#44403C` on `#E7E5E4` |

Dark mode uses the same hues with slightly lower contrast backgrounds.

**Type:** `system-ui` stack. Body 15 px, line height 1.5. Page title 22 px, weight 600. Table text 14 px. IDs and keys in `ui-monospace`.

**Layout:** left navigation 208 px wide (Overview, Messages, Send, Templates, Senders, Webhooks, Suppressions, API keys), sign-out at the bottom. Content maximum width 960 px, padding 24 px. Borders 1 px, corner radius 8 px, no shadows.

**Components (the whole list):** table, status pill, card, form field (label above the field, focus ring), button (primary, secondary, danger), copy box (monospace text with a copy button, and the line "Copy it now. You will not see it again." for secrets), empty state (one sentence and one action), flash message (one line, top of the page).

**Copy rules:** sentence case. Plain words ("Queued", not "Enqueued"). No exclamation marks. Errors say what to do next.

**Accessibility:** every input has a visible label. Focus is always visible. Colour contrast meets WCAG AA. Tables have header cells. Pages work without JavaScript, except the copy buttons and the status refresh.

### 34.7 Tests

- Each route in 34.4 has a MockMvc test for the happy path and for a missing session (redirect to login).
- Tenant isolation: a user from tenant A opening a message of tenant B gets `404`.
- CSRF: every POST without a token is refused.
- Lockout: 5 wrong passwords block the email for 15 minutes, and the message is the same for a wrong email.
- Sensitive content: the message detail HTML of an OTP message contains no OTP value and no full recipient (test by searching the rendered page).
- Send form double submit: the same hidden key, sent twice, creates one message.
- Suspended tenant: send form disabled, banner shown.

### 34.8 Done when (phase 8)

The owner signs in, sends a test SMS, sees the message move to DELIVERED on its detail page without reloading, creates an API key (shown once), publishes template version 2 and points live at it, adds a webhook endpoint (secret shown once), adds a sender and copies its DNS records, and removes a suppression.

### 34.9 Added to the MVP checklist (section 33)

- [ ] The owner signs in, and a wrong password shows the generic message.
- [ ] A message detail page moves from SENT to DELIVERED on its own.
- [ ] A key is shown once, and revoking it stops it working within 5 minutes (cache TTL).
- [ ] A template version can be published, and a published version cannot be edited.
- [ ] A user from another tenant cannot open a message by ID.

---

*End of section 34.*

---

## 35. React frontend (replaces the server-rendered pages in 34.2 and 34.4)

**Implemented first slice:** `frontend/` uses React 19, TypeScript, Vite 7, hash navigation under `/app/`, and same-origin fetch. It provides operator-provisioned tenant accounts, sign-in and sign-out, paginated notification history, an auto-refreshing attempt timeline, and a test-send form backed by live templates. Spring Security protects `/app/api/**` with Redis-backed sessions and CSRF; the bearer API is unchanged. Login submits URL-encoded credentials, and the client obtains the CSRF header and value from `GET /app/api/csrf` before each write. The Docker build packages the compiled UI. The tables below include the broader planned dashboard, not just the endpoints and screens already shipped.

### 35.1 Stack

| Part | Choice | Why |
| --- | --- | --- |
| UI library | React 18 with TypeScript | Familiar, and easy for Copilot to generate |
| Build | Vite 5 | Fast dev server, simple static build |
| Routing | React Router 6 (`basename="/app"`) | Standard |
| Data fetching | TanStack Query 5 | Caching, retries, and `refetchInterval` for the status page |
| Styling | One stylesheet, `app.css`, with CSS variables; no UI kit | Keeps the classy look from section 34.6 |
| Unit tests | Vitest and React Testing Library | Runs in seconds |
| End-to-end test | Playwright, one happy-path test | Sign in, send a fake SMS, see DELIVERED |

No state library. Server state lives in TanStack Query. Form state is local `useState`.

### 35.2 JSON API for the dashboard

All endpoints are under `/app/api`. They call the same services as the public API. Response shapes for messages, errors, and keys match sections 19 and 31.

**Session and CSRF**

- Session: Spring Session in Redis, cookie `SESSION`, `HttpOnly`, `Secure`, `SameSite=Lax`.
- CSRF: Spring Security `CookieCsrfTokenRepository.withHttpOnlyFalse()`. The cookie `XSRF-TOKEN` is readable by JavaScript. The client sends it back in the `X-XSRF-TOKEN` header on every POST, PUT, and DELETE.
- Tokens are never stored in `localStorage`.

| Method and path | Purpose | Body or result |
| --- | --- | --- |
| `POST /app/api/login` | Sign in | Body `{email, password}`. `200 {tenant, user}`. `401` with the generic message. |
| `POST /app/api/logout` | Sign out | `204` |
| `GET /app/api/me` | Current session (used by the route guard) | `200 {tenant: {name, plan, status}, user: {email}}`, or `401` |
| `GET /app/api/overview` | Overview cards | `{acceptedToday, deliveredShare7d, deferredNow, failedToday, quota: {used, limit, month}, recentFailures: [...]}` |
| `GET /app/api/messages?status=&channel=&cursor=&limit=50` | Message list | `{items: [{id, createdAt, channel, recipientMasked, template, status, priority}], nextCursor}` |
| `GET /app/api/messages/{id}` | Message detail | As in section 31, plus `final: boolean`. No content, no full recipient. |
| `POST /app/api/messages` | Send a test message | Same body as section 19.1. Sends the `Idempotency-Key` header from the form. `202`. |
| `GET /app/api/templates` | List | `{items: [{name, channel, sensitive, liveVersion}]}` |
| `POST /app/api/templates` | Create (draft version 1) | `201` |
| `GET /app/api/templates/{name}` | Detail with all versions | `{..., versions: [{n, status, subject, textBody, htmlBody, variables}]}` |
| `PUT /app/api/templates/{name}/versions/{n}` | Save a draft | Only drafts. A published version returns `409`. |
| `POST /app/api/templates/{name}/versions` | New draft from the latest published version | `201` |
| `POST /app/api/templates/{name}/versions/{n}/publish` | Publish | `200` |
| `PUT /app/api/templates/{name}/live` | Set live version (body `{version}`) | `200` |
| `GET /app/api/keys` | List keys | `{items: [{id, prefix, status, createdAt, lastUsedAt}]}` |
| `POST /app/api/keys` | Create key | `201 {id, key, prefix}`. Shown once. |
| `POST /app/api/keys/{id}/revoke` | Revoke | `200` |
| `GET /app/api/webhooks`, `POST /app/api/webhooks`, `POST /app/api/webhooks/{id}/disable` | Endpoints | `POST` returns `{..., signingSecret}` once |
| `GET /app/api/senders`, `POST /app/api/senders`, `GET /app/api/senders/{id}`, `POST /app/api/senders/{id}/verify` | Sender identities | `GET {id}` includes `dnsRecords` |
| `GET /app/api/suppressions`, `POST /app/api/suppressions/{hash}/remove` | Suppressions | List shows a hash prefix only |
| `POST /app/api/suppressions/check` | Check an address | Body `{address}`. `200 {email: {suppressed}, sms: {suppressed}}` |

Anything under `/app` that is not `/app/api` returns the React app (see 35.5).

### 35.3 Frontend file layout

```
frontend/
  package.json
  vite.config.ts
  index.html
  src/
    main.tsx                  React root, providers
    App.tsx                   routes
    api/client.ts             fetch wrapper, CSRF header, error type
    api/types.ts              response types (mirror section 31)
    auth/RequireSession.tsx   route guard
    components/
      Shell.tsx               nav and layout
      StatusPill.tsx          status text and colour
      CopyBox.tsx             copy-once secrets
      EmptyState.tsx
      FlashMessage.tsx
    pages/
      Login.tsx
      Overview.tsx
      Messages.tsx
      MessageDetail.tsx
      Send.tsx
      Keys.tsx
      Templates.tsx
      TemplateDetail.tsx
      Webhooks.tsx
      Senders.tsx
      SenderDetail.tsx
      Suppressions.tsx
    styles/app.css
  tests/
    StatusPill.test.tsx
    Send.test.tsx
  e2e/
    happy-path.spec.ts
```

### 35.4 Starter code

**`src/api/client.ts`**

```ts
export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string) {
    super(message);
  }
}

function csrfToken(): string {
  const match = document.cookie.match(/(?:^|; )XSRF-TOKEN=([^;]+)/);
  return match ? decodeURIComponent(match[1]) : '';
}

export async function api<T>(path: string, init: RequestInit = {}): Promise<T> {
  const method = (init.method ?? 'GET').toUpperCase();
  const headers = new Headers(init.headers);
  headers.set('Accept', 'application/json');
  if (init.body !== undefined) headers.set('Content-Type', 'application/json');
  if (method !== 'GET') headers.set('X-XSRF-TOKEN', csrfToken());

  const res = await fetch(`/app/api${path}`, {
    ...init,
    method,
    headers,
    credentials: 'same-origin',
  });
  if (res.status === 204) return undefined as T;

  const body = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new ApiError(
      res.status,
      body?.error?.code ?? 'ERROR',
      body?.error?.message ?? 'Something went wrong. Try again.',
    );
  }
  return body as T;
}
```

**`src/auth/RequireSession.tsx`**

```tsx
import { useQuery } from '@tanstack/react-query';
import { Navigate, useLocation } from 'react-router-dom';
import { api, ApiError } from '../api/client';

export function RequireSession({ children }: { children: JSX.Element }) {
  const location = useLocation();
  const me = useQuery({
    queryKey: ['me'],
    queryFn: () => api<{ tenant: { name: string }; user: { email: string } }>('/me'),
    retry: (count, err) => !(err instanceof ApiError && err.status === 401) && count < 2,
  });

  if (me.isPending) return <p className="muted">Loading</p>;
  if (me.isError) return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  return children;
}
```

**`src/App.tsx`**

```tsx
import { BrowserRouter, Route, Routes } from 'react-router-dom';
import { RequireSession } from './auth/RequireSession';
import { Shell } from './components/Shell';
import { Login } from './pages/Login';
import { Overview } from './pages/Overview';
import { Messages } from './pages/Messages';
import { MessageDetail } from './pages/MessageDetail';
import { Send } from './pages/Send';
// the other pages are imported the same way

export function App() {
  return (
    <BrowserRouter basename="/app">
      <Routes>
        <Route path="/login" element={<Login />} />
        <Route element={<RequireSession><Shell /></RequireSession>}>
          <Route index element={<Overview />} />
          <Route path="messages" element={<Messages />} />
          <Route path="messages/:id" element={<MessageDetail />} />
          <Route path="send" element={<Send />} />
          {/* templates, senders, webhooks, suppressions, keys */}
        </Route>
      </Routes>
    </BrowserRouter>
  );
}
```

**`src/pages/MessageDetail.tsx`** (polls until the status is final)

```tsx
import { useQuery } from '@tanstack/react-query';
import { useParams } from 'react-router-dom';
import { api } from '../api/client';
import { StatusPill } from '../components/StatusPill';
import type { MessageDetail as Detail } from '../api/types';

export function MessageDetail() {
  const { id = '' } = useParams();
  const q = useQuery({
    queryKey: ['message', id],
    queryFn: () => api<Detail>(`/messages/${id}`),
    refetchInterval: (query) => (query.state.data?.final ? false : 3000),
  });

  if (q.isPending) return <p className="muted">Loading</p>;
  if (q.isError) return <p className="error">This message was not found.</p>;

  const m = q.data;
  return (
    <section>
      <h1>Message</h1>
      <p><StatusPill status={m.status} /> <span className="muted">{m.statusReason ?? ''}</span></p>
      <dl className="facts">
        <dt>Recipient</dt><dd>{m.recipientMasked}</dd>
        <dt>Template</dt><dd>{m.template.name} v{m.template.version}</dd>
        <dt>Priority</dt><dd>{m.priority}</dd>
      </dl>
      <h2>Attempts</h2>
      <table>
        <thead><tr><th>#</th><th>Provider</th><th>Status</th><th>Provider ID</th><th>Error</th></tr></thead>
        <tbody>
          {m.attempts.map((a) => (
            <tr key={a.attemptNo}>
              <td>{a.attemptNo}</td><td>{a.provider}</td><td>{a.status}</td>
              <td className="mono">{a.providerMessageId ?? '-'}</td><td>{a.errorCode ?? '-'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  );
}
```

**`src/pages/Send.tsx`** (one key per form, so a double click creates one message)

```tsx
import { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { api, ApiError } from '../api/client';

export function Send() {
  const [idemKey] = useState(() => crypto.randomUUID());
  const [to, setTo] = useState('');
  const [templateName, setTemplateName] = useState('otp-login');
  const [otp, setOtp] = useState('');
  const [error, setError] = useState<string | null>(null);

  const send = useMutation({
    mutationFn: () =>
      api<{ id: string }>('/messages', {
        method: 'POST',
        headers: { 'Idempotency-Key': idemKey },
        body: JSON.stringify({
          channel: 'SMS', to, priority: 'HIGH', template: templateName, variables: { otp },
        }),
      }),
    onError: (e) => setError(e instanceof ApiError ? e.message : 'Could not send. Try again.'),
  });

  return (
    <form onSubmit={(e) => { e.preventDefault(); setError(null); send.mutate(); }}>
      <h1>Send a test message</h1>
      <label>To<input value={to} onChange={(e) => setTo(e.target.value)} placeholder="+919876543210" /></label>
      <label>Template<input value={templateName} onChange={(e) => setTemplateName(e.target.value)} /></label>
      <label>OTP<input value={otp} onChange={(e) => setOtp(e.target.value)} /></label>
      {error && <p className="error" role="alert">{error}</p>}
      <button type="submit" disabled={send.isPending}>{send.isPending ? 'Sending' : 'Send'}</button>
    </form>
  );
}
```

**`src/components/StatusPill.tsx`**

```tsx
const LABELS: Record<string, string> = {
  QUEUED: 'Queued', CLAIMED: 'Queued', SENDING: 'Sending', SENT: 'Sent',
  DELIVERED: 'Delivered', FAILED: 'Failed', CANCELLED: 'Cancelled',
};

export function StatusPill({ status }: { status: string }) {
  const tone = status === 'DELIVERED' ? 'ok'
    : status === 'SENT' ? 'info'
    : status === 'FAILED' ? 'bad'
    : status === 'CANCELLED' ? 'neutral'
    : 'pending';
  return <span className={`pill pill-${tone}`}>{LABELS[status] ?? status}</span>;
}
```

**`src/styles/app.css`** (the colour tokens from section 34.6)

```css
:root {
  --bg: #FAFAF9; --surface: #FFFFFF; --border: #E7E5E4;
  --text: #1C1917; --muted: #78716C; --focus: #6366F1;
  --radius: 8px; --font: system-ui, -apple-system, Segoe UI, sans-serif;
  color-scheme: light;
}
@media (prefers-color-scheme: dark) {
  :root {
    --bg: #0C0A09; --surface: #1C1917; --border: #292524;
    --text: #FAFAF9; --muted: #A8A29E;
    color-scheme: dark;
  }
}
body { margin: 0; background: var(--bg); color: var(--text); font: 15px/1.5 var(--font); }
main { max-width: 960px; padding: 24px; }
.muted { color: var(--muted); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.pill { padding: 2px 8px; border-radius: 999px; font-size: 13px; }
.pill-ok { color: #166534; background: #DCFCE7; }
.pill-info { color: #1E40AF; background: #DBEAFE; }
.pill-pending { color: #92400E; background: #FEF3C7; }
.pill-bad { color: #991B1B; background: #FEE2E2; }
.pill-neutral { color: #44403C; background: #E7E5E4; }
:focus-visible { outline: 2px solid var(--focus); outline-offset: 2px; }
```

### 35.5 Build and serving

- Development: run Vite on port 5173. Its proxy sends `/app/api` to `http://localhost:8080`, so cookies and CSRF behave the same as in production.
- Production: `npm run build` writes to `frontend/dist`. The Gradle build copies it to `src/main/resources/static/app/`, and Spring Boot serves it.
- SPA fallback: a controller forwards `/app` and any `/app/**` path with no dot in it, and not under `/app/api`, to `forward:/app/index.html`.
- Security headers on `/app`: `Content-Security-Policy: default-src 'self'; style-src 'self'; img-src 'self' data:; frame-ancestors 'none'`.
- React escapes all text. Do not use `dangerouslySetInnerHTML`. The template editor shows the body as plain text.

### 35.6 Rules for the frontend

- Never show the full recipient, message content, or variable values, even though the API never returns them.
- Show one-time secrets (API key, webhook secret) in `CopyBox` only, with the "Copy it now" line. Do not keep them in state after the user leaves the page.
- Every mutation invalidates the matching query key (for example, creating a key invalidates `['keys']`).
- A `401` from any call sends the user to `/login` (the guard handles this).
- All copy follows section 34.6.

### 35.7 Tests

- **Vitest:** `StatusPill` maps each status to the right text and tone. `Send` creates one idempotency key per mount, and sends the same key on a second click.
- **React Testing Library:** `Login` shows the generic error on `401`. `CopyBox` copies and shows the warning.
- **Backend (MockMvc):** each `/app/api` endpoint has tests for success, no session (`401`), missing CSRF header (`403`), and another tenant's ID (`404`).
- **Playwright (one test):** sign in, send an SMS to the fake provider, and wait for DELIVERED on the detail page.

### 35.8 Changes to phase 8 (section 26)

Phase 8 now means: the React app with the screens in 34.1, the JSON endpoints in 35.2, and the tests in 35.7.

---

*End of section 35.*

---

## 36. Repository, build, and deployment (for Copilot)

This section is the file-level plan. Create the files in the order in 36.10. Every file named here is required.

### 36.1 Repository layout

```
nudge/
  backend/                      Gradle project (Java 21, Spring Boot 3.3)
    build.gradle.kts
    settings.gradle.kts
    src/main/java/com/example/nudge/...
    src/main/resources/
      application.yml
      application-fake.yml
      db/migration/V1__init.sql
      db/migration/V2__seed.sql
      static/app/                 (filled by the frontend build, 36.2)
    src/test/java/com/example/nudge/...
  frontend/                     Vite React app (section 35)
  deploy/
    docker-compose.yml
    nginx/nginx.conf
    rabbitmq/definitions.json
    k8s/                        Kubernetes manifests (36.7)
  Dockerfile
  .env.example
  .github/workflows/ci.yml
  README.md
```

Flyway runs `V1__init.sql` (section 5 and the schema additions in 32.1 and 34.3, combined) and `V2__seed.sql` (section 32.2, plus the routing rows in 17.2). Migrations are never edited after they ship. A change is a new `V3`, and so on.

### 36.2 Build (Gradle)

- Plugins: `java`, `org.springframework.boot` 3.3.x, `io.spring.dependency-management`.
- Dependencies (runtime): `spring-boot-starter-web`, `spring-boot-starter-validation`, `spring-boot-starter-security`, `spring-boot-starter-data-jpa`, `spring-boot-starter-jdbc`, `spring-boot-starter-data-redis`, `spring-boot-starter-amqp`, `spring-boot-starter-actuator`, `spring-session-data-redis`, `micrometer-registry-prometheus`, `flyway-core`, `flyway-database-postgresql`, `postgresql` (driver), `com.github.f4b6a3:ulid-creator`, `com.samskivert:jmustache`, `io.github.resilience4j:resilience4j-circuitbreaker` (timing only, section 14.4).
- Test dependencies: `spring-boot-starter-test`, `spring-security-test`, `org.testcontainers:postgresql`, `org.testcontainers:rabbitmq`, `org.testcontainers:junit-jupiter`, `com.redis:testcontainers-redis`, `org.wiremock:wiremock-standalone`.
- Frontend into the jar: a Gradle task `buildFrontend` runs `npm ci` and `npm run build` in `frontend/`. The task `processResources` depends on it and copies `frontend/dist` to `src/main/resources/static/app/`.
- Java toolchain: 21. Source encoding UTF-8.

### 36.3 Dockerfile (multi-stage)

```dockerfile
# 1. frontend
FROM node:20-alpine AS web
WORKDIR /src/frontend
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# 2. backend
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY backend/ ./backend/
COPY --from=web /src/frontend/dist ./backend/src/main/resources/static/app/
RUN cd backend && ./gradlew bootJar -x test --no-daemon

# 3. runtime
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 notify
USER 10001
WORKDIR /app
COPY --from=build /src/backend/build/libs/*.jar app.jar
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
```

The image runs as a non-root user. The `MODE` variable (36.5) chooses the role.

### 36.4 Local stack: `deploy/docker-compose.yml`

Services:

- `postgres`: image `postgres:16`, database `notify`, volume for data, healthcheck with `pg_isready`.
- `redis`: image `redis:7`, healthcheck with `redis-cli ping`.
- `rabbitmq`: image `rabbitmq:3.13-management`, ports `5672` and `15672` (management UI, local only). It loads `deploy/rabbitmq/definitions.json` (queues, exchange, bindings, `x-delivery-limit`). The file is generated from section 13.2.
- `migrate`: same image as the app, `MODE=migrate`. Runs Flyway and the seed, then exits 0. Other services wait for it to finish successfully.
- `api-1`, `api-2`: image from the Dockerfile, `MODE=api`. No published ports. Both sit behind `nginx`.
- `worker`: `MODE=worker`, scaled with `docker compose up --scale worker=2`.
- `nginx`: image `nginx:1.27-alpine`, port `8080` on the host, mounts `deploy/nginx/nginx.conf`. Depends on both API containers.
- `wiremock` (profile `fake`): image `wiremock/wiremock`, serves fake SendGrid and Twilio endpoints. The app uses `application-fake.yml` to point at it.

All secrets come from `.env` (copied from `.env.example`). `.env` is in `.gitignore`.

### 36.5 Run modes (`NOTIFY_MODE`)

| Mode | Starts | Used by |
| --- | --- | --- |
| `migrate` | Flyway, seed, partitions, RabbitMQ topology. Then exits. | Local `migrate` service, Kubernetes pre-deploy Job |
| `api` | HTTP, the outbox poller, the janitor, the inbox processor, the inbound callbacks | API pods |
| `worker` | The three RabbitMQ listeners, the client webhook dispatcher | Worker pods |
| `all` | Everything | Single-process local runs and tests |

Wire this with `@ConditionalOnProperty("notify.mode")` or a small `ModeGuard` class. The outbox poller, janitor, and inbox processor run only in `api` and `all`. The listeners run only in `worker` and `all`.

### 36.6 Nginx: `deploy/nginx/nginx.conf`

What it must do:

- `upstream api { server api-1:8080; server api-2:8080; }` (in Kubernetes, the Service replaces this).
- Port 80. Redirect HTTP to HTTPS when running behind a TLS terminator (production). Local compose serves plain HTTP.
- Pass these to the app: `Host`, `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Request-Id` (generated if missing).
- `location /app/` and `location /v1/` and `location /admin/`: `proxy_pass http://api`. Timeouts: connect 2 s, read 15 s, send 15 s.
- `location /v1/provider-callbacks/`: `client_max_body_size 1m`. Only this path accepts provider traffic.
- `location /actuator/`: allowed only from the private ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `127.0.0.1`), otherwise `403`. Probes come from inside the cluster.
- `location /admin/`: allowed only from the private ranges, in addition to the admin token.
- Security headers on all responses: `X-Content-Type-Options nosniff`, `Referrer-Policy strict-origin-when-cross-origin`, `Strict-Transport-Security` (production only).
- `client_max_body_size 64k` on all other paths.
- `gzip on` for JSON and CSS.
- Access log in JSON with the request ID, but never the request body or query string containing a token.

### 36.7 Kubernetes: `deploy/k8s/`

Decisions:

- **Postgres, Redis, RabbitMQ in production are managed services** (for example Amazon RDS for PostgreSQL, Amazon ElastiCache for Redis, Amazon MQ or CloudAMQP for RabbitMQ). Nothing stateful runs inside the cluster for the MVP. Their connection URLs go into a Secret.
- Migrations run once as a release Job (`java -jar app.jar migrate`) before starting the new API and worker (`SPRING_FLYWAY_ENABLED=false`). The migration process starts only the database and Flyway configuration, not Nudge's web server or background jobs. Use expand/contract changes compatible with the previous runtime during rolling deploys.
- The namespace is `notify`.

Files (each a separate YAML file):

| File | Contents |
| --- | --- |
| `namespace.yaml` | Namespace `notify` |
| `configmap.yaml` | Non-secret settings: `NOTIFY_MODE` is not here (set per Deployment). Holds `EMAIL_FROM`, `SMS_FROM`, `NOTIFY_LOG_FORMAT=json`, `SPRING_PROFILES_ACTIVE=prod`. |
| `secret.example.yaml` | Empty template listing the keys (see 3). The real Secret is created by the CI pipeline or by hand, never committed. |
| `migrate-job.yaml` | Job, `NOTIFY_MODE=migrate`, `backoffLimit: 2`, `restartPolicy: Never`. Run before the rollout. |
| `api-deployment.yaml` | Deployment `notify-api`, 2 replicas. `NOTIFY_MODE=api`. Readiness `/actuator/health/readiness` on port 8080. Liveness `/actuator/health/liveness`. Resources: requests 250m CPU and 512Mi, limits 1 CPU and 1Gi. `preStop` runs `sleep 10` so the load balancer stops sending first. `terminationGracePeriodSeconds: 45`. |
| `api-service.yaml` | ClusterIP Service `notify-api` on port 80 to 8080. |
| `api-hpa.yaml` | HorizontalPodAutoscaler for `notify-api`: min 2, max 10, target CPU 70 %. |
| `worker-deployment.yaml` | Deployment `notify-worker`, 2 replicas. `NOTIFY_MODE=worker`. Liveness only (workers have no HTTP port, so the probe is an actuator endpoint on port 8081). `terminationGracePeriodSeconds: 45`. |
| `worker-scaledobject.yaml` | Optional. KEDA ScaledObject that scales `notify-worker` on the length of `notif.high`, `notif.normal`, and `notif.low`. Min 2, max 20. Skip if KEDA is not installed. |
| `pdb.yaml` | PodDisruptionBudget, `minAvailable: 1`, for each Deployment. |
| `ingress.yaml` | Ingress class `nginx`. Host `notify.example.com`. Paths `/app`, `/v1`, `/admin` go to `notify-api`. TLS through cert-manager (`cert-manager.io/cluster-issuer: letsencrypt-prod`). `nginx.ingress.kubernetes.io/proxy-body-size: 64k`, and `1m` for the callbacks path. |
| `networkpolicy.yaml` | Only the ingress controller can reach `notify-api`. Only `notify-api` and `notify-worker` can reach the database endpoints. |

Note on Nginx: in Kubernetes, the ingress controller (ingress-nginx) replaces the Nginx container. The rules in 36.6 are applied as ingress annotations and a ConfigMap for ingress-nginx.

### 36.8 CI: `.github/workflows/ci.yml`

On every push and pull request:

1. Set up Java 21 and Node 20. Cache Gradle and npm.
2. Backend: `./gradlew test` (Testcontainers needs Docker, which GitHub runners provide).
3. Frontend: `npm ci`, `npm run test` (Vitest), `npm run build`.
4. Playwright end-to-end test against the compose stack (`docker compose up -d`, then `npx playwright test`).
5. On a push to `main` only: build the image, tag it with the commit SHA, push to the registry, then apply the manifests in `deploy/k8s/` with `kubectl apply` (migrate Job first, then Deployments).

### 36.9 Configuration files

- `application.yml`: every value in section 15, with environment-variable placeholders for secrets (section 3). Default profile is local.
- `application-fake.yml`: provider base URLs point at WireMock; the sender and signature keys are test values.
- `application-prod.yml`: TLS to the managed services is on; the actuator is restricted to the management port; log format is JSON.
- `.env.example`: each variable from section 3, with a placeholder value, and the compose-only settings.

### 36.10 Build order for Copilot

1. `backend/build.gradle.kts`, `settings.gradle.kts`, the package skeleton (section 4).
2. `V1__init.sql` (section 5 plus 32.1 and 34.3), `V2__seed.sql` (32.2 and 17.2).
3. `common`, `security`, `ratelimit`, the Redis and RabbitMQ configuration classes, `ModeGuard`.
4. `auth`, `admin`, `tenancy` (section 20 and 7.1 step 1).
5. `notification` (AcceptService, IdempotencyService, StateTransitions), `template`, `suppression`, `sender`.
6. `outbox`, `worker`, `provider` (both adapters, the fake profile), `routing`.
7. `callback`, `webhook`, `janitor`, `retention`.
8. The `/app/api` controllers (section 35.2), then `frontend/`.
9. `Dockerfile`, `deploy/docker-compose.yml`, `deploy/nginx/nginx.conf`, `deploy/rabbitmq/definitions.json`.
10. `deploy/k8s/*`, `.github/workflows/ci.yml`, `README.md`.
11. Tests from sections 25 and 35.7, written alongside steps 3 to 8.

After step 9, the stack runs locally with `docker compose up`. After step 11, the MVP checklist in section 33 is the acceptance test.

---

*End of section 36.*
