package com.jyoka.modelmesh.routing;

/** No provider can serve the request as asked (HTTP 422). Thrown before any provider is called. */
public class NoCapableProviderException extends RuntimeException {
    public NoCapableProviderException(String message) {
        super(message);
    }
}
