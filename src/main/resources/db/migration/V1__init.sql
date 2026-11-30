CREATE TABLE plans (
  id text PRIMARY KEY,
  rate_per_minute int NOT NULL CHECK (rate_per_minute > 0),
  monthly_quota bigint NOT NULL CHECK (monthly_quota > 0),
  high_priority_share numeric(4,2) NOT NULL,
  channels text[] NOT NULL,
  max_active_keys int NOT NULL DEFAULT 3
);

CREATE TABLE tenants (
  id uuid PRIMARY KEY,
  name text NOT NULL,
  plan_id text NOT NULL REFERENCES plans(id),
  status text NOT NULL CHECK (status IN ('ACTIVE','SUSPENDED')),
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  key_hash bytea NOT NULL UNIQUE,
  key_prefix text NOT NULL,
  status text NOT NULL CHECK (status IN ('ACTIVE','REVOKED')),
  created_at timestamptz NOT NULL DEFAULT now(),
  last_used_at timestamptz,
  revoked_at timestamptz
);
CREATE INDEX api_keys_tenant_idx ON api_keys (tenant_id);

CREATE TABLE sender_identities (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  channel text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  value text NOT NULL,
  provider_id text NOT NULL,
  provider_ref text,
  status text NOT NULL CHECK (status IN ('PENDING','VERIFIED','FAILED')),
  dns_records jsonb,
  verified_at timestamptz,
  checked_at timestamptz,
  UNIQUE (channel, value)
);

CREATE TABLE suppressions (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  channel text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  recipient_hash bytea NOT NULL,
  reason text NOT NULL CHECK (reason IN ('HARD_BOUNCE','COMPLAINT','UNSUBSCRIBE','MANUAL')),
  created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, channel, recipient_hash)
);

CREATE TABLE templates (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  name text NOT NULL,
  channel text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  sensitive boolean NOT NULL DEFAULT false,
  live_version_id uuid,
  UNIQUE (tenant_id, name)
);

CREATE TABLE template_versions (
  id uuid PRIMARY KEY,
  template_id uuid NOT NULL REFERENCES templates(id),
  version_no int NOT NULL CHECK (version_no >= 1),
  subject text,
  text_body text NOT NULL,
  html_body text,
  variables text[] NOT NULL,
  status text NOT NULL CHECK (status IN ('DRAFT','PUBLISHED','ARCHIVED')),
  sms_registration_id text,
  published_at timestamptz,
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

CREATE TABLE idempotency_keys (
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  idem_key text NOT NULL CHECK (char_length(idem_key) BETWEEN 1 AND 255),
  notification_id char(26) NOT NULL,
  request_hash bytea NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL,
  PRIMARY KEY (tenant_id, idem_key)
);
CREATE INDEX idempotency_keys_expiry_idx ON idempotency_keys (expires_at);

CREATE TABLE notifications (
  id char(26) NOT NULL,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  channel text NOT NULL CHECK (channel IN ('EMAIL','SMS','PUSH')),
  priority text NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
  sensitive boolean NOT NULL DEFAULT false,
  recipient_enc bytea NOT NULL,
  recipient_hash bytea NOT NULL,
  recipient_masked text NOT NULL,
  template_version_id uuid,
  sender_identity_id uuid,
  content_enc bytea,
  status text NOT NULL CHECK (status IN ('QUEUED','CLAIMED','SENDING','SENT','DELIVERED','FAILED')),
  status_reason text,
  claims int NOT NULL DEFAULT 0,
  attempts int NOT NULL DEFAULT 0,
  deferrals int NOT NULL DEFAULT 0,
  max_attempts int NOT NULL,
  give_up_at timestamptz NOT NULL,
  lease_until timestamptz,
  stuck_after timestamptz NOT NULL,
  client_idem_key text NOT NULL,
  final_at timestamptz,
  created_at timestamptz NOT NULL,
  updated_at timestamptz NOT NULL,
  PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);
CREATE INDEX notifications_tenant_time_idx ON notifications (tenant_id, created_at DESC);
CREATE INDEX notifications_open_idx ON notifications (stuck_after)
  WHERE status IN ('QUEUED','CLAIMED','SENDING','SENT');

CREATE TABLE notifications_default PARTITION OF notifications DEFAULT;
DO $$
DECLARE
  month_start date := date_trunc('month', now())::date;
  next_month date := (date_trunc('month', now()) + interval '1 month')::date;
  month_after_next date := (date_trunc('month', now()) + interval '2 months')::date;
BEGIN
  EXECUTE format('CREATE TABLE notifications_%s PARTITION OF notifications FOR VALUES FROM (%L) TO (%L)',
                 to_char(month_start, 'YYYY_MM'), month_start, next_month);
  EXECUTE format('CREATE TABLE notifications_%s PARTITION OF notifications FOR VALUES FROM (%L) TO (%L)',
                 to_char(next_month, 'YYYY_MM'), next_month, month_after_next);
END $$;

CREATE TABLE attempts (
  id bigserial PRIMARY KEY,
  notification_id char(26) NOT NULL,
  attempt_no int NOT NULL CHECK (attempt_no >= 1),
  provider_id text NOT NULL,
  provider_message_id text,
  status text NOT NULL CHECK (status IN ('SENDING','SENT','DELIVERED','FAILED','ABANDONED','DEFERRED')),
  error_code text,
  error_detail text,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (notification_id, attempt_no),
  UNIQUE (provider_id, provider_message_id)
);
CREATE INDEX attempts_created_idx ON attempts (created_at);

CREATE TABLE outbox (
  id bigserial PRIMARY KEY,
  notification_id char(26) NOT NULL,
  created_at_n timestamptz NOT NULL,
  priority text NOT NULL CHECK (priority IN ('HIGH','NORMAL','LOW')),
  status text NOT NULL CHECK (status IN ('NEW','PUBLISHED','FAILED','CANCELLED')),
  publish_attempts int NOT NULL DEFAULT 0,
  next_attempt_at timestamptz NOT NULL DEFAULT now(),
  created_at timestamptz NOT NULL DEFAULT now(),
  published_at timestamptz
);
CREATE INDEX outbox_ready_idx ON outbox (priority, next_attempt_at, id) WHERE status = 'NEW';
CREATE INDEX outbox_published_idx ON outbox (published_at) WHERE status = 'PUBLISHED';

CREATE TABLE inbox_events (
  id bigserial PRIMARY KEY,
  source text NOT NULL,
  event_id text NOT NULL,
  payload jsonb NOT NULL,
  received_at timestamptz NOT NULL DEFAULT now(),
  processed_at timestamptz,
  UNIQUE (source, event_id)
);
CREATE INDEX inbox_unprocessed_idx ON inbox_events (received_at) WHERE processed_at IS NULL;

CREATE TABLE providers (
  id text PRIMARY KEY,
  channel text NOT NULL,
  enabled boolean NOT NULL DEFAULT true,
  supports_lookup boolean NOT NULL DEFAULT false,
  cost_score numeric NOT NULL,
  speed_score numeric NOT NULL,
  quality_score numeric NOT NULL
);
CREATE TABLE routing_rules (
  channel text NOT NULL,
  priority text NOT NULL,
  cost_weight numeric NOT NULL,
  speed_weight numeric NOT NULL,
  quality_weight numeric NOT NULL,
  PRIMARY KEY (channel, priority)
);
CREATE TABLE usage_counters (
  tenant_id uuid NOT NULL,
  month char(7) NOT NULL,
  channel text NOT NULL,
  sent_count bigint NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, month, channel)
);

CREATE TABLE webhook_endpoints (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  url text NOT NULL,
  signing_secret_enc bytea NOT NULL,
  events text[] NOT NULL,
  status text NOT NULL CHECK (status IN ('ACTIVE','DISABLED'))
);
CREATE TABLE webhook_deliveries (
  id uuid PRIMARY KEY,
  endpoint_id uuid NOT NULL REFERENCES webhook_endpoints(id),
  event_id text NOT NULL UNIQUE,
  notification_id char(26) NOT NULL,
  payload jsonb NOT NULL,
  status text NOT NULL CHECK (status IN ('PENDING','DELIVERED','GAVE_UP')),
  tries int NOT NULL DEFAULT 0,
  next_try_at timestamptz NOT NULL DEFAULT now(),
  last_error text,
  created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX webhook_due_idx ON webhook_deliveries (next_try_at) WHERE status = 'PENDING';

CREATE TABLE users (
  id uuid PRIMARY KEY,
  tenant_id uuid NOT NULL REFERENCES tenants(id),
  email text NOT NULL UNIQUE,
  password_hash text NOT NULL,
  role text NOT NULL CHECK (role IN ('OWNER')),
  created_at timestamptz NOT NULL DEFAULT now(),
  last_login_at timestamptz
);
