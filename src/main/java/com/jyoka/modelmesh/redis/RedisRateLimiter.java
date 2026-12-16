package com.jyoka.modelmesh.redis;

import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * Token bucket shared by every gateway instance that uses the same Redis.
 * The whole refill-and-take step runs as one Lua script inside Redis, so two
 * instances can never both take the last token. Redis's own clock is used, so
 * instances do not need synchronised clocks.
 *
 * If Redis cannot be reached the limiter does not fail the request: it falls
 * back to an in-memory limiter, so limits apply per instance until Redis is
 * back. Falling back is counted in {@link #fallbacks()}.
 */
public class RedisRateLimiter extends RateLimiter {

    static final String SCRIPT = String.join("\n",
            "local t = redis.call('TIME')",
            "local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)",
            "local cap = tonumber(ARGV[1])",
            "local rate = tonumber(ARGV[2])",
            "local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')",
            "local tokens = tonumber(data[1])",
            "local ts = tonumber(data[2])",
            "if tokens == nil then tokens = cap; ts = now end",
            "local elapsed = math.max(0, now - ts)",
            "tokens = math.min(cap, tokens + elapsed * rate / 1000)",
            "local allowed = 0",
            "local retry = 0",
            "if tokens >= 1 then",
            "  tokens = tokens - 1",
            "  allowed = 1",
            "elseif rate > 0 then",
            "  retry = math.ceil((1 - tokens) * 1000 / rate)",
            "else",
            "  retry = 60000",
            "end",
            "redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))",
            "local ttl = 60000",
            "if rate > 0 then ttl = math.ceil(cap / rate * 1000) + 1000 end",
            "redis.call('PEXPIRE', KEYS[1], ttl)",
            "return {allowed, retry}");

    private final RedisClient redis;
    private final RateLimiter fallback;
    private final double capacity;
    private final double refillPerSecond;
    private final LongAdder fallbacks = new LongAdder();

    public RedisRateLimiter(RedisClient redis, double capacity, double refillPerSecond) {
        super(capacity, refillPerSecond);
        this.redis = redis;
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.fallback = new RateLimiter(capacity, refillPerSecond);
    }

    @Override
    public void check(String clientId) {
        String id = (clientId == null || clientId.isBlank()) ? "anonymous" : clientId;
        List<?> reply;
        try {
            Object raw = redis.command("EVAL", SCRIPT, "1", "mm:rl:" + id,
                    Double.toString(capacity), Double.toString(refillPerSecond));
            reply = (List<?>) raw;
        } catch (RuntimeException e) {
            fallbacks.increment();
            fallback.check(clientId);
            return;
        }
        long allowed = (Long) reply.get(0);
        if (allowed != 1) {
            throw new RateLimitExceededException(id, (Long) reply.get(1));
        }
    }

    /** How many checks were answered by the in-memory limiter because Redis was unreachable. */
    public long fallbacks() {
        return fallbacks.sum();
    }
}
