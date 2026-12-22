package com.jyoka.modelmesh.idempotency;

/**
 * Remembers, per idempotency key, whether a request is running or has finished and what it answered.
 * Keys are scoped by the caller (see {@link IdempotencyService}); the store only sees the scoped string.
 */
public interface IdempotencyStore {

    enum Kind {
        /** The key was free; this caller now owns it and must call complete or release. */
        NEW,
        /** The same key, with the same request, is running right now. */
        IN_PROGRESS,
        /** The key finished with the same request; {@code body} is the stored answer. */
        REPLAY,
        /** The key is known but with a different request. */
        MISMATCH
    }

    record Claim(Kind kind, String body) {
        static final Claim NEW = new Claim(Kind.NEW, null);
        static final Claim IN_PROGRESS = new Claim(Kind.IN_PROGRESS, null);
        static final Claim MISMATCH = new Claim(Kind.MISMATCH, null);

        static Claim replay(String body) {
            return new Claim(Kind.REPLAY, body);
        }
    }

    /**
     * Atomically takes the key if it is free. A claim that is never completed or released expires after
     * inProgressMs, so a crashed instance cannot block a key for long.
     */
    Claim claim(String scopedKey, String fingerprint, long inProgressMs);

    /** Stores the answer for ttlMs. */
    void complete(String scopedKey, String fingerprint, String body, long ttlMs);

    /** Frees the key (the request failed, so the client may try again). */
    void release(String scopedKey);
}
