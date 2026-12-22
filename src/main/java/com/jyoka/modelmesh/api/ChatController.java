package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.idempotency.Fingerprint;
import com.jyoka.modelmesh.idempotency.IdempotencyService;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.routing.RouteOptions;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.util.MiniJson;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final IdempotencyService idempotency;

    public ChatController(ChatService service) {
        this(service, null);
    }

    @Autowired
    public ChatController(ChatService service, IdempotencyService idempotency) {
        this.service = service;
        this.idempotency = idempotency;
    }

    /**
     * Optional headers:
     * X-Route-By: "cost" or "latency" overrides the default routing strategy.
     * X-Require: capabilities the provider must have, comma separated (for example reasoning,long-context).
     * X-Max-Cost-Usd: the most this request may cost, estimated before the call (for example 0.002).
     * X-Timeout-Ms: the longest the whole request may take, retries and failover included.
     * Cache-Control: no-cache skips the cache lookup and fetches a fresh answer.
     * Idempotency-Key: makes the request safe to repeat. The same key with the same request returns the first
     * answer (marked Idempotent-Replay: true) and does not call a provider again; the same key while the first
     * request is still running is a 409; the same key with a different request is a 422.
     */
    @PostMapping("/chat")
    public ChatResponse chat(@Valid @RequestBody ChatRequest request,
                             @RequestHeader(value = "X-Route-By", required = false) String routeBy,
                             @RequestHeader(value = "Cache-Control", required = false) String cacheControl,
                             @RequestHeader(value = "X-Require", required = false) String require,
                             @RequestHeader(value = "X-Max-Cost-Usd", required = false) String maxCostUsd,
                             @RequestHeader(value = "X-Timeout-Ms", required = false) String timeoutMs,
                             @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller,
                             @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                             HttpServletResponse response) {
        if (idempotencyKey == null || idempotency == null) {
            return chat(request, routeBy, cacheControl, require, maxCostUsd, timeoutMs, caller);
        }
        String tenant = caller == null ? null : caller.tenant();
        String fingerprint = Fingerprint.of("chat", request.prompt(), request.clientId(), routeBy, require,
                maxCostUsd, timeoutMs, cacheControl);
        IdempotencyService.Result result = idempotency.run(tenant, idempotencyKey, fingerprint,
                () -> ChatResponseCodec.toJson(chat(request, routeBy, cacheControl, require, maxCostUsd, timeoutMs,
                        caller)));
        if (result.replay() && response != null) {
            response.setHeader("Idempotent-Replay", "true");
        }
        return ChatResponseCodec.fromJson(result.body());
    }

    /** Without the idempotency key. */
    public ChatResponse chat(ChatRequest request, String routeBy, String cacheControl, String require,
                             String maxCostUsd, String timeoutMs, Caller caller) {
        boolean bypassCache = cacheControl != null
                && cacheControl.toLowerCase(Locale.ROOT).contains("no-cache");
        long start = System.nanoTime();
        String tenant = caller == null ? null : caller.tenant();
        RouteOptions options = RouteOptions.fromHeaders(routeBy, require, maxCostUsd, timeoutMs, tenant);
        ChatService.ChatResult result = service.ask(request, options, bypassCache);
        long ms = (System.nanoTime() - start) / 1_000_000;
        return new ChatResponse(result.text(), result.provider(), ms, result.attempts(),
                result.failovers(), result.cache(), result.model(), result.usage(), result.finishReason(),
                result.costUsd());
    }

    /** Without the capability, budget and deadline headers. */
    public ChatResponse chat(ChatRequest request, String routeBy, String cacheControl, Caller caller) {
        return chat(request, routeBy, cacheControl, null, null, null, caller);
    }

    /**
     * The same request as /chat, answered as server-sent events: the text arrives piece by piece
     * (events meta, delta..., done). Same headers, same authentication, rate limit and cache.
     * A failure before the first piece is a normal HTTP error (429, 502, 503, 504) as for /chat.
     * A failure after the stream has started is sent as an "error" event, since the 200 status
     * has already gone out.
     */
    @PostMapping("/chat/stream")
    public void stream(@Valid @RequestBody ChatRequest request,
                       @RequestHeader(value = "X-Route-By", required = false) String routeBy,
                       @RequestHeader(value = "Cache-Control", required = false) String cacheControl,
                       @RequestHeader(value = "X-Require", required = false) String require,
                       @RequestHeader(value = "X-Max-Cost-Usd", required = false) String maxCostUsd,
                       @RequestHeader(value = "X-Timeout-Ms", required = false) String timeoutMs,
                       @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller,
                       HttpServletResponse response) throws IOException {
        boolean bypassCache = cacheControl != null
                && cacheControl.toLowerCase(Locale.ROOT).contains("no-cache");
        String tenant = caller == null ? null : caller.tenant();
        SseWriter sse = new SseWriter(response, System.nanoTime());
        ChatService.ChatResult result;
        try {
            RouteOptions options = RouteOptions.fromHeaders(routeBy, require, maxCostUsd, timeoutMs, tenant);
            result = service.askStreaming(request, options, bypassCache, sse);
        } catch (RuntimeException e) {
            ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(e);
            if (sse.started()) {
                String code = e instanceof StreamInterruptedException ? "stream_interrupted"
                        : rendered == null ? "error" : rendered.code();
                sse.error(code, String.valueOf(e.getMessage()));
                return;
            }
            if (rendered == null) {
                throw e;
            }
            writeJsonError(response, rendered);
            return;
        }
        sse.done(result);
    }

    /** Without the capability, budget and deadline headers. */
    public void stream(ChatRequest request, String routeBy, String cacheControl, Caller caller,
                       HttpServletResponse response) throws IOException {
        stream(request, routeBy, cacheControl, null, null, null, caller, response);
    }

    private static void writeJsonError(HttpServletResponse response, ApiExceptionHandler.Rendered rendered)
            throws IOException {
        response.setStatus(rendered.status());
        if (rendered.retryAfterSeconds() > 0) {
            response.setHeader("Retry-After", String.valueOf(rendered.retryAfterSeconds()));
        }
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":" + MiniJson.quote(rendered.code())
                + ",\"message\":" + MiniJson.quote(String.valueOf(rendered.message())) + "}");
    }

    /** For callers that have no authenticated caller (authentication off, and unit tests). */
    public ChatResponse chat(ChatRequest request, String routeBy, String cacheControl) {
        return chat(request, routeBy, cacheControl, null);
    }
}
