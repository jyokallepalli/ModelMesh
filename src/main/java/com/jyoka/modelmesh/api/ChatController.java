package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.Provider;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatController {
    private final Provider provider;

    public ChatController(Provider provider) {
        this.provider = provider;
    }

    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request) {
        long start = System.nanoTime();
        String text = provider.chat(request);
        long ms = (System.nanoTime() - start) / 1_000_000;
        return new ChatResponse(text, provider.name(), ms);
    }
}
