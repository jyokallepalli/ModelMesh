package com.jyoka.modelmesh.redis;

/** Redis could not be reached, answered with an error, or sent something unexpected. */
public class RedisException extends RuntimeException {
    public RedisException(String message) {
        super(message);
    }

    public RedisException(String message, Throwable cause) {
        super(message, cause);
    }
}
