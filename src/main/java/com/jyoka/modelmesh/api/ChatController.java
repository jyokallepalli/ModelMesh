package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.gateway.GatewayResult;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
public class ChatController {
    private final Gateway gateway;

    public ChatController(Gateway gateway) {
        this.gateway = gateway;
    }

    /** Optional header X-Route-By: "cost" or "latency" overrides the default routing strategy. */
    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request,
                             @RequestHeader(value = "X-Route-By", required = false) String routeBy) {
        long start = System.nanoTime();
        GatewayResult result = gateway.handle(request, routeBy);
        long ms = (System.nanoTime() - start) / 1_000_000;
        return new ChatResponse(result.text(), result.provider(), ms, result.attempts(), result.failovers());
    }
}
