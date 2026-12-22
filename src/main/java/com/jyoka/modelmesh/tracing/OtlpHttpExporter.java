package com.jyoka.modelmesh.tracing;

import com.jyoka.modelmesh.util.MiniJson;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends finished spans to an OpenTelemetry collector (Jaeger, the OpenTelemetry Collector, Tempo) as OTLP over
 * HTTP with a JSON body, {@code POST <endpoint>/v1/traces}. No OpenTelemetry library is needed.
 *
 * Spans go into a bounded queue; a background thread sends them in batches. If the queue is full the span is
 * dropped and counted. If the collector is down the batch is dropped and counted, with one warning every 30
 * seconds. A request never waits for any of this.
 */
public final class OtlpHttpExporter implements SpanExporter {
    private static final Logger log = LoggerFactory.getLogger(OtlpHttpExporter.class);

    private final URI uri;
    private final String serviceName;
    private final String instanceId;
    private final BlockingQueue<Span> queue;
    private final int batchSize;
    private final long flushMs;
    private final HttpClient http;
    private final Thread worker;
    private volatile boolean running = true;
    private final AtomicLong exported = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failedBatches = new AtomicLong();
    private volatile long lastWarning;

    public OtlpHttpExporter(String endpoint, String serviceName, String instanceId) {
        this(endpoint, serviceName, instanceId, 2048, 100, 1000);
    }

    public OtlpHttpExporter(String endpoint, String serviceName, String instanceId, int queueSize, int batchSize,
                            long flushMs) {
        this.uri = URI.create(tracesUrl(endpoint));
        this.serviceName = serviceName;
        this.instanceId = instanceId;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, queueSize));
        this.batchSize = Math.max(1, batchSize);
        this.flushMs = Math.max(10, flushMs);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        this.worker = new Thread(this::loop, "otlp-exporter");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** "http://jaeger:4318" and "http://jaeger:4318/" both become "http://jaeger:4318/v1/traces". */
    static String tracesUrl(String endpoint) {
        String e = endpoint.trim();
        while (e.endsWith("/")) {
            e = e.substring(0, e.length() - 1);
        }
        return e.endsWith("/v1/traces") ? e : e + "/v1/traces";
    }

    @Override
    public void export(Span span) {
        if (!running || !queue.offer(span)) {
            dropped.incrementAndGet();
        }
    }

    public long exported() {
        return exported.get();
    }

    public long dropped() {
        return dropped.get();
    }

    public long failedBatches() {
        return failedBatches.get();
    }

    private void loop() {
        while (running || !queue.isEmpty()) {
            try {
                Span first = queue.poll(flushMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                List<Span> batch = new ArrayList<>();
                batch.add(first);
                queue.drainTo(batch, batchSize - 1);
                send(batch);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void send(List<Span> batch) {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(batch, serviceName, instanceId)))
                    .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 == 2) {
                exported.addAndGet(batch.size());
                return;
            }
            failed(batch.size(), "HTTP " + response.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed(batch.size(), "interrupted");
        } catch (Exception e) {
            failed(batch.size(), e.toString());
        }
    }

    private void failed(int spans, String why) {
        failedBatches.incrementAndGet();
        dropped.addAndGet(spans);
        long now = System.currentTimeMillis();
        if (now - lastWarning > 30_000) {
            lastWarning = now;
            log.warn("Could not send {} spans to {} ({}). Spans are dropped while the collector is unreachable.",
                    spans, uri, why);
        }
    }

    /** Stops accepting spans and gives the queue up to 3 seconds to drain. */
    @Override
    public void close() {
        running = false;
        try {
            worker.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        worker.interrupt();
    }

    /** The OTLP/JSON body for a batch of spans (ids are hex, 64-bit numbers are strings, as the format requires). */
    static String toJson(List<Span> spans, String serviceName, String instanceId) {
        StringBuilder sb = new StringBuilder(256 + spans.size() * 300);
        sb.append("{\"resourceSpans\":[{\"resource\":{\"attributes\":[");
        sb.append(attribute("service.name", serviceName));
        if (instanceId != null && !instanceId.isBlank()) {
            sb.append(',').append(attribute("service.instance.id", instanceId));
        }
        sb.append("]},\"scopeSpans\":[{\"scope\":{\"name\":\"modelmesh\"},\"spans\":[");
        boolean firstSpan = true;
        for (Span s : spans) {
            if (!firstSpan) {
                sb.append(',');
            }
            firstSpan = false;
            sb.append("{\"traceId\":\"").append(s.traceId()).append("\",\"spanId\":\"").append(s.spanId()).append('"');
            if (s.parentSpanId() != null) {
                sb.append(",\"parentSpanId\":\"").append(s.parentSpanId()).append('"');
            }
            sb.append(",\"name\":").append(MiniJson.quote(s.name()));
            sb.append(",\"kind\":").append(s.kind().otlp);
            sb.append(",\"startTimeUnixNano\":\"").append(s.startEpochNanos()).append('"');
            sb.append(",\"endTimeUnixNano\":\"").append(s.endEpochNanos()).append('"');
            sb.append(",\"attributes\":[");
            boolean firstAttr = true;
            for (Map.Entry<String, Object> a : s.attributes().entrySet()) {
                if (!firstAttr) {
                    sb.append(',');
                }
                firstAttr = false;
                sb.append(attribute(a.getKey(), a.getValue()));
            }
            sb.append(']');
            if (s.errorMessage() != null) {
                sb.append(",\"status\":{\"code\":2,\"message\":").append(MiniJson.quote(s.errorMessage())).append('}');
            }
            sb.append('}');
        }
        sb.append("]}]}]}");
        return sb.toString();
    }

    private static String attribute(String key, Object value) {
        String v;
        if (value instanceof Long l) {
            v = "{\"intValue\":\"" + l + "\"}";
        } else if (value instanceof Double d) {
            v = "{\"doubleValue\":" + (Double.isFinite(d) ? d.toString() : "0") + "}";
        } else if (value instanceof Boolean b) {
            v = "{\"boolValue\":" + b + "}";
        } else {
            v = "{\"stringValue\":" + MiniJson.quote(String.valueOf(value)) + "}";
        }
        return "{\"key\":" + MiniJson.quote(key) + ",\"value\":" + v + "}";
    }
}
