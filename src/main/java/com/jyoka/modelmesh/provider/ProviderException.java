package com.jyoka.modelmesh.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.BAD_GATEWAY)
public class ProviderException extends RuntimeException {
    public ProviderException(String message) {
        super(message);
    }
}
