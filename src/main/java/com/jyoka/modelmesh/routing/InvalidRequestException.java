package com.jyoka.modelmesh.routing;

/** A routing option (a header) has a value that makes no sense (HTTP 400). */
public class InvalidRequestException extends RuntimeException {
    public InvalidRequestException(String message) {
        super(message);
    }
}
