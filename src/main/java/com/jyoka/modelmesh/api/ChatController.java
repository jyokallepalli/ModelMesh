package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.security.Caller;
import jakarta.validation.Valid;
import java.util.Locale;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatController {
    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    /**
     * Optional headers:
     * X-Route-By: "cost" or "latency" overrides the default routing strategy.
     * Cache-Control: no-cache skips the cache lookup and fetches a fresh answer.
     */
    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request,
                             @RequestHeader(value = "X-Route-By", required = false) String routeBy,
                             @RequestHeader(value = "Cache-Control", required = false) String cacheControl,
                             @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller) {
        boolean bypassCache = cacheControl != null
                && cacheControl.toLowerCase(Locale.ROOT).contains("no-cache");
        long start = System.nanoTime();
        String tenant = caller == null ? null : caller.tenant();
        ChatService.ChatResult result = service.handle(request, routeBy, bypassCache, tenant);
        long ms = (System.nanoTime() - start) / 1_000_000;
        return new ChatResponse(result.text(), result.provider(), ms, result.attempts(),
                result.failovers(), result.cache());
    }

    /** For callers that have no authenticated caller (authentication off, and unit tests). */
    public ChatResponse chat(ChatRequest request, String routeBy, String cacheControl) {
        return chat(request, routeBy, cacheControl, null);
    }
}
