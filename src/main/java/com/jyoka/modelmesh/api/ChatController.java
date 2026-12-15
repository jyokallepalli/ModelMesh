package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.resilience.CallResult;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatController {
    private final Provider provider;
    private final ResilientCaller caller;

    public ChatController(Provider provider, ResilientCaller caller) {
        this.provider = provider;
        this.caller = caller;
    }

    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request) {
        long start = System.nanoTime();
        CallResult result = caller.call(provider, request);
        long ms = (System.nanoTime() - start) / 1_000_000;
        return new ChatResponse(result.text(), provider.name(), ms, result.attempts());
    }
}
