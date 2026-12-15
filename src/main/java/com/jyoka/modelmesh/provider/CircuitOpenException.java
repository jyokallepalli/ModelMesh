package com.jyoka.modelmesh.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

/** Thrown instead of calling a provider whose circuit breaker is open. */
@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
public class CircuitOpenException extends ProviderException {
    public CircuitOpenException(String message) {
        super(message);
    }
}
