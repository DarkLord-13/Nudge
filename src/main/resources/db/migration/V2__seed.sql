INSERT INTO plans (id, rate_per_minute, monthly_quota, high_priority_share, channels, max_active_keys)
VALUES
  ('STARTER', 100, 1000, 0.20, ARRAY['EMAIL','SMS'], 3),
  ('PRO', 1000, 100000, 0.20, ARRAY['EMAIL','SMS'], 5)
ON CONFLICT (id) DO UPDATE SET
  rate_per_minute = EXCLUDED.rate_per_minute,
  monthly_quota = EXCLUDED.monthly_quota,
  high_priority_share = EXCLUDED.high_priority_share,
  channels = EXCLUDED.channels,
  max_active_keys = EXCLUDED.max_active_keys;

INSERT INTO providers (id, channel, enabled, supports_lookup, cost_score, speed_score, quality_score)
VALUES
  ('sendgrid', 'EMAIL', true, false, 0.7, 0.8, 0.9),
  ('twilio', 'SMS', true, true, 0.7, 0.8, 0.9)
ON CONFLICT (id) DO UPDATE SET
  channel = EXCLUDED.channel,
  enabled = EXCLUDED.enabled,
  supports_lookup = EXCLUDED.supports_lookup,
  cost_score = EXCLUDED.cost_score,
  speed_score = EXCLUDED.speed_score,
  quality_score = EXCLUDED.quality_score;

INSERT INTO routing_rules (channel, priority, cost_weight, speed_weight, quality_weight)
SELECT c.channel, p.priority, p.cost_weight, p.speed_weight, p.quality_weight
FROM (VALUES ('EMAIL'), ('SMS')) AS c(channel)
CROSS JOIN (VALUES
  ('HIGH', 0.1::numeric, 0.6::numeric, 0.3::numeric),
  ('NORMAL', 0.3::numeric, 0.3::numeric, 0.4::numeric),
  ('LOW', 0.6::numeric, 0.1::numeric, 0.3::numeric)
) AS p(priority, cost_weight, speed_weight, quality_weight)
ON CONFLICT (channel, priority) DO UPDATE SET
  cost_weight = EXCLUDED.cost_weight,
  speed_weight = EXCLUDED.speed_weight,
  quality_weight = EXCLUDED.quality_weight;
