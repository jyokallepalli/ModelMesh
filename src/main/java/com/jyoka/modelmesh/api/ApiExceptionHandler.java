package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.CircuitOpenException;
import com.jyoka.modelmesh.provider.ProviderException;
import com.jyoka.modelmesh.provider.ProviderTimeoutException;
import com.jyoka.modelmesh.ratelimit.RateLimitExceededException;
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

    @ExceptionHandler(ProviderTimeoutException.class)
    public ResponseEntity<Map<String, Object>> timeout(ProviderTimeoutException e) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(error("gateway_timeout", e.getMessage()));
    }

    @ExceptionHandler(CircuitOpenException.class)
    public ResponseEntity<Map<String, Object>> circuitOpen(CircuitOpenException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error("unavailable", e.getMessage()));
    }

    @ExceptionHandler(ProviderException.class)
    public ResponseEntity<Map<String, Object>> providerError(ProviderException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(error("provider_error", e.getMessage()));
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("message", message);
        return body;
    }
}
