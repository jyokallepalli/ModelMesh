package com.jyoka.modelmesh.idempotency;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes a request safe to repeat. A client that sends {@code Idempotency-Key: k} and gets no answer (timeout,
 * dropped connection) can send the same request with the same key again: the work is done once, and every
 * repeat gets the stored answer back.
 *
 * <ul>
 *   <li>Same key, same request, finished: the stored answer again (the caller marks it with Idempotent-Replay).</li>
 *   <li>Same key, same request, still running: {@link IdempotencyInProgressException} (409). Nothing runs twice.</li>
 *   <li>Same key, different request: {@link IdempotencyMismatchException} (422).</li>
 *   <li>The work failed: the key is freed, so a retry runs it again. Only successes are remembered.</li>
 * </ul>
 *
 * Keys are per tenant: two tenants may use the same key string without seeing each other's answers.
 * If the store cannot be reached the request runs unprotected (a duplicate is possible during that outage)
 * and is counted as "error"; the gateway stays available.
 */
public class IdempotencyService {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    static final int MAX_KEY_LENGTH = 128;

    public record Result(String body, boolean replay) {}

    private final IdempotencyStore store;
    private final long ttlMs;
    private final long inProgressMs;
    private final Metrics metrics;

    public IdempotencyService(IdempotencyStore store, long ttlMs, long inProgressMs, Metrics metrics) {
        this.store = store;
        this.ttlMs = ttlMs;
        this.inProgressMs = inProgressMs;
        this.metrics = metrics;
    }

    /** 1 to 128 characters of letters, digits and . _ - : ; anything else is a 400. */
    public static String validate(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidRequestException("Idempotency-Key must be 1 to " + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = c < 128 && Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == ':';
            if (!ok) {
                throw new InvalidRequestException(
                        "Idempotency-Key may only contain letters, digits and the characters . _ - :");
            }
        }
        return key;
    }

    /**
     * @param work runs at most once per key; returns the answer as text to store
     */
    public Result run(String tenant, String key, String fingerprint, Supplier<String> work) {
        return run(tenant, key, fingerprint, work, inProgressMs);
    }

    /**
     * The same, with its own time that the key is held while the work runs. If the instance dies in the middle, a retry
     * gets 409 until this time is over, so quick work (accepting a job) should use a short one.
     */
    public Result run(String tenant, String key, String fingerprint, Supplier<String> work, long holdMs) {
        validate(key);
        String scoped = (tenant == null ? "anonymous" : tenant) + "|" + key;
        IdempotencyStore.Claim claim;
        try {
            claim = store.claim(scoped, fingerprint, Math.max(1, holdMs));
        } catch (RuntimeException e) {
            metrics.idempotency("error");
            log.warn("Idempotency store unavailable ({}); running the request without protection", e.toString());
            return new Result(work.get(), false);
        }
        switch (claim.kind()) {
            case REPLAY:
                metrics.idempotency("replay");
                return new Result(claim.body(), true);
            case IN_PROGRESS:
                metrics.idempotency("in_progress");
                throw new IdempotencyInProgressException();
            case MISMATCH:
                metrics.idempotency("mismatch");
                throw new IdempotencyMismatchException();
            default:
                break;
        }
        metrics.idempotency("new");
        String body;
        try {
            body = work.get();
        } catch (RuntimeException e) {
            safely(() -> store.release(scoped));
            throw e;
        }
        safely(() -> store.complete(scoped, fingerprint, body, ttlMs));
        return new Result(body, false);
    }

    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("Idempotency store update failed: {}", e.toString());
        }
    }
}
