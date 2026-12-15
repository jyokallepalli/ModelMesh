package com.jyoka.modelmesh.provider;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.GATEWAY_TIMEOUT)
public class ProviderTimeoutException extends ProviderException {
    public ProviderTimeoutException(String message) {
        super(message);
    }
}
