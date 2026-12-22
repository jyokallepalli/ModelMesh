package com.jyoka.modelmesh.provider;

/**
 * A provider failed after it had already started sending text. The client has part of
 * an answer, so the gateway cannot quietly switch to another provider: it ends the
 * stream with an error instead.
 */
public class StreamInterruptedException extends ProviderException {
    public StreamInterruptedException(String message) {
        super(message);
    }
}
