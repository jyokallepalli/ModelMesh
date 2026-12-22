package com.jyoka.modelmesh.idempotency;

import com.jyoka.modelmesh.redis.RedisClient;
import java.nio.charset.StandardCharsets;

/**
 * Idempotency keys shared by every gateway instance that uses the same Redis, so a retry that lands on a
 * different instance is still recognised. One Redis string per key:
 * {@code P\n<fingerprint>} while the request runs, {@code D\n<fingerprint>\n<body>} once it has finished.
 * The key is taken with SET NX, so two instances cannot both start the same request. Redis expires the entries.
 *
 * Redis errors are thrown to the caller (see {@link IdempotencyService}, which decides to carry on without protection).
 */
public class RedisIdempotencyStore implements IdempotencyStore {
    private static final String PREFIX = "mm:idem:";

    private final RedisClient redis;

    public RedisIdempotencyStore(RedisClient redis) {
        this.redis = redis;
    }

    @Override
    public Claim claim(String scopedKey, String fingerprint, long inProgressMs) {
        String key = PREFIX + scopedKey;
        for (int attempt = 0; attempt < 3; attempt++) {
            Object set = redis.command("SET", key, "P\n" + fingerprint, "NX", "PX",
                    Long.toString(Math.max(1, inProgressMs)));
            if ("OK".equals(set)) {
                return Claim.NEW;
            }
            byte[] raw = (byte[]) redis.command("GET", key);
            if (raw == null) {
                continue; // it expired between the two commands: try to take it again
            }
            String value = new String(raw, StandardCharsets.UTF_8);
            String[] parts = value.split("\n", 3);
            if (parts.length < 2 || !parts[1].equals(fingerprint)) {
                return Claim.MISMATCH;
            }
            return parts[0].equals("D") && parts.length == 3 ? Claim.replay(parts[2]) : Claim.IN_PROGRESS;
        }
        return Claim.IN_PROGRESS;
    }

    @Override
    public void complete(String scopedKey, String fingerprint, String body, long ttlMs) {
        redis.command("SET", PREFIX + scopedKey, "D\n" + fingerprint + "\n" + body, "PX",
                Long.toString(Math.max(1, ttlMs)));
    }

    @Override
    public void release(String scopedKey) {
        redis.command("DEL", PREFIX + scopedKey);
    }
}
