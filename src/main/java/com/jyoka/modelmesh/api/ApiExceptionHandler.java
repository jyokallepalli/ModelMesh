package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.idempotency.IdempotencyInProgressException;
import com.jyoka.modelmesh.budget.BudgetExceededException;
import com.jyoka.modelmesh.idempotency.IdempotencyMismatchException;
import com.jyoka.modelmesh.jobs.JobNotFoundException;
import com.jyoka.modelmesh.jobs.JobQueueFullException;
import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.DeadlineExceededException;
import com.jyoka.modelmesh.provider.ProviderBusyException;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
import com.jyoka.modelmesh.routing.InvalidRequestException;
import com.jyoka.modelmesh.routing.NoCapableProviderException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Turns gateway failures into JSON errors that say what went wrong. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> rateLimited(RateLimitExceededException e) {
        long seconds = Math.max(1, (e.retryAfterMs() + 999) / 1000);
        Map<String, Object> body = error("rate_limited", e.getMessage());
        body.put("retryAfterMs", e.retryAfterMs());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(seconds))
                .body(body);
    }

    @ExceptionHandler(DeadlineExceededException.class)
    public ResponseEntity<Map<String, Object>> deadline(DeadlineExceededException e) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(error("deadline_exceeded", e.getMessage()));
    }

    @ExceptionHandler(NoCapableProviderException.class)
    public ResponseEntity<Map<String, Object>> noCapableProvider(NoCapableProviderException e) {
        return ResponseEntity.status(422).body(error("no_capable_provider", e.getMessage()));
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<Map<String, Object>> invalid(InvalidRequestException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(error("invalid_request", e.getMessage()));
    }

    @ExceptionHandler(ProviderTimeoutException.class)
    public ResponseEntity<Map<String, Object>> timeout(ProviderTimeoutException e) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(error("gateway_timeout", e.getMessage()));
    }

    @ExceptionHandler(ProviderBusyException.class)
    public ResponseEntity<Map<String, Object>> overloaded(ProviderBusyException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                .body(error("overloaded", e.getMessage()));
    }

    @ExceptionHandler(CircuitOpenException.class)
    public ResponseEntity<Map<String, Object>> circuitOpen(CircuitOpenException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error("unavailable", e.getMessage()));
    }

    @ExceptionHandler(IdempotencyInProgressException.class)
    public ResponseEntity<Map<String, Object>> idempotencyInProgress(IdempotencyInProgressException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).header("Retry-After", "1")
                .body(error("idempotency_in_progress", e.getMessage()));
    }

    @ExceptionHandler(IdempotencyMismatchException.class)
    public ResponseEntity<Map<String, Object>> idempotencyMismatch(IdempotencyMismatchException e) {
        return ResponseEntity.status(422).body(error("idempotency_key_reused", e.getMessage()));
    }

    @ExceptionHandler(JobNotFoundException.class)
    public ResponseEntity<Map<String, Object>> jobNotFound(JobNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("not_found", e.getMessage()));
    }

    @ExceptionHandler(BudgetExceededException.class)
    public ResponseEntity<Map<String, Object>> budgetExceeded(BudgetExceededException e) {
        Map<String, Object> body = error("budget_exceeded", e.getMessage());
        body.put("limitUsd", e.limitUsd());
        body.put("spentUsd", e.spentUsd());
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(e.retryAfterSeconds())).body(body);
    }

    @ExceptionHandler(JobQueueFullException.class)
    public ResponseEntity<Map<String, Object>> jobQueueFull(JobQueueFullException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "5")
                .body(error("queue_full", e.getMessage()));
    }

    @ExceptionHandler(ProviderException.class)
    public ResponseEntity<Map<String, Object>> providerError(ProviderException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(error("provider_error", e.getMessage()));
    }

    /** How a gateway failure is shown to the client: HTTP status, error code, message, Retry-After seconds (or 0). */
    public record Rendered(int status, String code, String message, long retryAfterSeconds) {}

    /**
     * The same mapping as the handlers above, for code that writes the error itself (the streaming
     * endpoint cannot use the handlers when the client asked for text/event-stream, because the
     * JSON error body would then not match the Accept header). Returns null for exceptions that
     * are not gateway failures.
     */
    public static Rendered describe(RuntimeException e) {
        if (e instanceof RateLimitExceededException r) {
            return new Rendered(429, "rate_limited", e.getMessage(), Math.max(1, (r.retryAfterMs() + 999) / 1000));
        }
        if (e instanceof DeadlineExceededException) {
            return new Rendered(504, "deadline_exceeded", e.getMessage(), 0);
        }
        if (e instanceof NoCapableProviderException) {
            return new Rendered(422, "no_capable_provider", e.getMessage(), 0);
        }
        if (e instanceof InvalidRequestException) {
            return new Rendered(400, "invalid_request", e.getMessage(), 0);
        }
        if (e instanceof ProviderTimeoutException) {
            return new Rendered(504, "gateway_timeout", e.getMessage(), 0);
        }
        if (e instanceof ProviderBusyException) {
            return new Rendered(503, "overloaded", e.getMessage(), 1);
        }
        if (e instanceof CircuitOpenException) {
            return new Rendered(503, "unavailable", e.getMessage(), 0);
        }
        if (e instanceof ProviderException) {
            return new Rendered(502, "provider_error", e.getMessage(), 0);
        }
        if (e instanceof IdempotencyInProgressException) {
            return new Rendered(409, "idempotency_in_progress", e.getMessage(), 1);
        }
        if (e instanceof IdempotencyMismatchException) {
            return new Rendered(422, "idempotency_key_reused", e.getMessage(), 0);
        }
        if (e instanceof JobNotFoundException) {
            return new Rendered(404, "not_found", e.getMessage(), 0);
        }
        if (e instanceof JobQueueFullException) {
            return new Rendered(503, "queue_full", e.getMessage(), 5);
        }
        if (e instanceof BudgetExceededException b) {
            return new Rendered(429, "budget_exceeded", e.getMessage(), b.retryAfterSeconds());
        }
        return null;
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        return body;
    }
}
