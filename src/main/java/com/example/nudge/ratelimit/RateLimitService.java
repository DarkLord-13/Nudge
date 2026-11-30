package com.example.nudge.ratelimit;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** Distributed token bucket with an explicitly degraded, one-third-capacity per-process Redis fallback. */
@Service
public class RateLimitService {
    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final DefaultRedisScript<String> TOKEN_BUCKET = new DefaultRedisScript<>("""
            local cap = tonumber(ARGV[1])
            local now = tonumber(ARGV[2])
            local refill = cap / 60
            local tokens = tonumber(redis.call('HGET', KEYS[1], 'tokens')) or cap
            local ts = tonumber(redis.call('HGET', KEYS[1], 'ts')) or now
            tokens = math.min(cap, tokens + math.max(0, now - ts) * refill)
            local allowed = 0
            local wait = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              wait = math.ceil((1 - tokens) / refill)
            end
            redis.call('HSET', KEYS[1], 'tokens', tokens, 'ts', now)
            redis.call('EXPIRE', KEYS[1], 120)
            return allowed .. '|' .. math.floor(tokens) .. '|' .. wait
            """, String.class);
    private final StringRedisTemplate redis;
    private final ConcurrentHashMap<String, LocalBucket> fallback = new ConcurrentHashMap<>();

    public RateLimitService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Result consume(String key, int perMinute) {
        long now = System.currentTimeMillis();
        try {
            String reply = redis.execute(TOKEN_BUCKET, List.of(key), Integer.toString(perMinute), Long.toString(now / 1000));
            if (reply == null) {
                throw new IllegalStateException("Redis returned no rate-limit result");
            }
            String[] parts = reply.split("\\|");
            return new Result("1".equals(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (DataAccessException exception) {
            log.warn("Redis unavailable for rate limiting; using per-pod fallback");
            return fallback.computeIfAbsent(key, ignored -> new LocalBucket())
                    .consume(Math.max(1, perMinute / 3), now);
        }
    }

    public record Result(boolean allowed, int remaining, int retryAfterSeconds) {
    }

    private static final class LocalBucket {
        private double tokens = -1;
        private long updatedAt;

        synchronized Result consume(int capacity, long now) {
            if (tokens < 0) {
                tokens = capacity;
                updatedAt = now;
            } else {
                tokens = Math.min(capacity, tokens + Math.max(0, now - updatedAt) * capacity / 60_000.0);
                updatedAt = now;
            }
            if (tokens >= 1) {
                tokens -= 1;
                return new Result(true, (int) tokens, 0);
            }
            return new Result(false, 0, (int) Math.ceil((1 - tokens) * 60.0 / capacity));
        }
    }
}
