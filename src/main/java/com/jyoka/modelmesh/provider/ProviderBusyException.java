package com.jyoka.modelmesh.provider;

/** The provider is at its concurrency limit, so the gateway skips it. Treated like an open circuit (HTTP 503). */
public class ProviderBusyException extends CircuitOpenException {
    public ProviderBusyException(String message) {
        super(message);
    }
}
