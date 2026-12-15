package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.resilience.CallResult;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatController {
    private final Router router;
    private final ResilientCaller caller;

    public ChatController(Router router, ResilientCaller caller) {
        this.router = router;
        this.caller = caller;
    }

    /** Optional header X-Route-By: "cost" or "latency" overrides the default routing strategy. */
    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request,
                             @RequestHeader(value = "X-Route-By", required = false) String routeBy) {
        Provider provider = router.choose(routeBy);
        long start = System.nanoTime();
        CallResult result = caller.call(provider, request);
        long ms = (System.nanoTime() - start) / 1_000_000;
        router.recordLatency(provider.name(), ms);
        return new ChatResponse(result.text(), provider.name(), ms, result.attempts());
    }
}
