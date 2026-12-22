package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.provider.StreamInterruptedException;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.util.MiniJson;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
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
                result.failovers(), result.cache(), result.model(), result.usage(), result.finishReason());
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
                       @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller,
                       HttpServletResponse response) throws IOException {
        boolean bypassCache = cacheControl != null
                && cacheControl.toLowerCase(Locale.ROOT).contains("no-cache");
        String tenant = caller == null ? null : caller.tenant();
        SseWriter sse = new SseWriter(response, System.nanoTime());
        ChatService.ChatResult result;
        try {
            result = service.stream(request, routeBy, bypassCache, tenant, sse);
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
