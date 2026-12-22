package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.StreamSink;
import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.util.MiniJson;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;

/**
 * Writes a streamed answer as server-sent events:
 *
 *   event: meta    {"provider":..., "model":...}        once, before the first piece
 *   event: delta   {"text":"..."}                        for every piece
 *   event: done    {provider, model, latencyMs, ttftMs, attempts, failovers, cache, finishReason, usage, costUsd}
 *   event: error   {"error":..., "message":...}          if the stream breaks after it started
 *
 * Nothing is written (not even the status line) until the first piece is ready. That is what
 * lets a failure before the first piece be answered with a normal HTTP error status. After
 * the first byte the status is 200 for good, so later failures can only be reported as an
 * error event.
 */
final class SseWriter implements StreamSink {
    private final HttpServletResponse response;
    private final long requestStartNanos;
    private boolean started;
    private boolean closed;
    private long firstPieceNanos;

    SseWriter(HttpServletResponse response, long requestStartNanos) {
        this.response = response;
        this.requestStartNanos = requestStartNanos;
    }

    synchronized boolean started() {
        return started;
    }

    @Override
    public synchronized void start(String provider, String model) {
        if (started || closed) {
            return;
        }
        started = true;
        response.setStatus(200);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        write("meta", "{\"provider\":" + MiniJson.quote(provider) + ",\"model\":" + MiniJson.quote(model) + "}");
    }

    @Override
    public synchronized void delta(String text) {
        if (closed) {
            return;
        }
        if (firstPieceNanos == 0) {
            firstPieceNanos = System.nanoTime();
        }
        write("delta", "{\"text\":" + MiniJson.quote(text) + "}");
    }

    /** The answer is complete. Also covers an answer that sent no pieces at all. */
    synchronized void done(ChatService.ChatResult result) {
        if (closed) {
            return;
        }
        start(result.provider(), result.model());
        long now = System.nanoTime();
        long ttftMs = firstPieceNanos == 0 ? 0 : (firstPieceNanos - requestStartNanos) / 1_000_000;
        Usage usage = result.usage();
        write("done", "{\"provider\":" + MiniJson.quote(result.provider())
                + ",\"model\":" + MiniJson.quote(result.model())
                + ",\"latencyMs\":" + (now - requestStartNanos) / 1_000_000
                + ",\"ttftMs\":" + ttftMs
                + ",\"attempts\":" + result.attempts()
                + ",\"failovers\":" + result.failovers()
                + ",\"cache\":" + MiniJson.quote(result.cache())
                + ",\"finishReason\":" + MiniJson.quote(result.finishReason())
                + ",\"usage\":{\"inputTokens\":" + usage.inputTokens()
                + ",\"outputTokens\":" + usage.outputTokens()
                + ",\"estimated\":" + usage.estimated() + "}"
                + ",\"costUsd\":" + result.costUsd() + "}");
        closed = true;
    }

    /** The stream broke after it had started. Late pieces from the failed provider are dropped. */
    synchronized void error(String code, String message) {
        if (closed) {
            return;
        }
        write("error", "{\"error\":" + MiniJson.quote(code) + ",\"message\":" + MiniJson.quote(message) + "}");
        closed = true;
    }

    private void write(String event, String json) {
        try {
            PrintWriter writer = response.getWriter();
            writer.write("event: " + event + "\ndata: " + json + "\n\n");
            writer.flush();
            if (writer.checkError()) {
                closed = true; // the client went away: stop writing, let the provider call finish
            }
        } catch (IOException e) {
            closed = true;
        }
    }
}
