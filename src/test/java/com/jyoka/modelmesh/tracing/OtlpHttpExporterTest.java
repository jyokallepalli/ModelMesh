package com.jyoka.modelmesh.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.util.MiniJson;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OtlpHttpExporterTest {

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> contentTypes = new CopyOnWriteArrayList<>();
    private volatile int status = 200;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startCollector() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", ex -> {
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            paths.add(ex.getRequestURI().getPath());
            contentTypes.add(ex.getRequestHeaders().getFirst("Content-Type"));
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
        return "http://localhost:" + server.getAddress().getPort();
    }

    private static void waitFor(java.util.function.BooleanSupplier condition) throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < end) {
            Thread.sleep(10);
        }
    }

    @Test
    void theEndpointBecomesTheTracesUrl() {
        assertThat(OtlpHttpExporter.tracesUrl("http://jaeger:4318")).isEqualTo("http://jaeger:4318/v1/traces");
        assertThat(OtlpHttpExporter.tracesUrl("http://jaeger:4318/")).isEqualTo("http://jaeger:4318/v1/traces");
        assertThat(OtlpHttpExporter.tracesUrl(" http://jaeger:4318/v1/traces "))
                .isEqualTo("http://jaeger:4318/v1/traces");
    }

    @Test
    @SuppressWarnings("unchecked")
    void spansArriveAsOtlpJsonWithIdsKindsAttributesAndErrors() throws Exception {
        String endpoint = startCollector();
        RecordingExporter keep = new RecordingExporter();
        Tracer tracer = Tracer.recording(keep, 1.0);
        Span root = tracer.startServer("POST /v1/chat", null);
        Span child;
        try (Tracer.Scope ignored = tracer.open(root)) {
            child = tracer.startChild("provider.call mock-a", Span.Kind.CLIENT);
            child.attr("mesh.provider", "mock-a").attr("mesh.attempts", 2).attr("cost", 0.25)
                    .attr("hedged", true).attr("quote", "say \"hi\"\nnewline").error("it broke");
            child.end();
        }
        root.end();

        try (OtlpHttpExporter exporter = new OtlpHttpExporter(endpoint, "modelmesh-test", "gw1")) {
            exporter.export(root);
            exporter.export(child);
            waitFor(() -> exporter.exported() == 2);
            assertThat(exporter.exported()).isEqualTo(2);
            assertThat(exporter.dropped()).isZero();
        }

        assertThat(paths).containsOnly("/v1/traces");
        assertThat(contentTypes.get(0)).isEqualTo("application/json");
        Map<String, Object> doc = (Map<String, Object>) MiniJson.parse(String.join("", bodies));
        Map<String, Object> resourceSpans = (Map<String, Object>) ((List<Object>) doc.get("resourceSpans")).get(0);
        Map<String, Object> resource = (Map<String, Object>) resourceSpans.get("resource");
        List<Map<String, Object>> resAttrs = (List<Map<String, Object>>) resource.get("attributes");
        assertThat(resAttrs.get(0).get("key")).isEqualTo("service.name");
        assertThat(((Map<String, Object>) resAttrs.get(0).get("value")).get("stringValue")).isEqualTo("modelmesh-test");
        assertThat(resAttrs.get(1).get("key")).isEqualTo("service.instance.id");

        Map<String, Object> scope = (Map<String, Object>) ((List<Object>) resourceSpans.get("scopeSpans")).get(0);
        List<Map<String, Object>> spans = (List<Map<String, Object>>) scope.get("spans");
        assertThat(spans).hasSize(2);
        Map<String, Object> sRoot = spans.get(0);
        Map<String, Object> sChild = spans.get(1);
        assertThat(sRoot.get("traceId")).isEqualTo(root.traceId());
        assertThat(sRoot.get("spanId")).isEqualTo(root.spanId());
        assertThat(sRoot.containsKey("parentSpanId")).isFalse();
        assertThat(sRoot.get("name")).isEqualTo("POST /v1/chat");
        assertThat(sRoot.get("kind")).isEqualTo(2.0);
        assertThat(sChild.get("traceId")).isEqualTo(root.traceId());
        assertThat(sChild.get("parentSpanId")).isEqualTo(root.spanId());
        assertThat(sChild.get("kind")).isEqualTo(3.0);
        assertThat(sChild.get("startTimeUnixNano")).isEqualTo(Long.toString(child.startEpochNanos()));
        assertThat(sChild.get("endTimeUnixNano")).isEqualTo(Long.toString(child.endEpochNanos()));
        assertThat(((Map<String, Object>) sChild.get("status")).get("code")).isEqualTo(2.0);
        assertThat(((Map<String, Object>) sChild.get("status")).get("message")).isEqualTo("it broke");
        assertThat(sRoot.containsKey("status")).isFalse();

        Map<String, Map<String, Object>> byKey = new java.util.HashMap<>();
        for (Map<String, Object> a : (List<Map<String, Object>>) sChild.get("attributes")) {
            byKey.put((String) a.get("key"), (Map<String, Object>) a.get("value"));
        }
        assertThat(byKey.get("mesh.provider").get("stringValue")).isEqualTo("mock-a");
        assertThat(byKey.get("mesh.attempts").get("intValue")).isEqualTo("2");
        assertThat(byKey.get("cost").get("doubleValue")).isEqualTo(0.25);
        assertThat(byKey.get("hedged").get("boolValue")).isEqualTo(true);
        assertThat(byKey.get("quote").get("stringValue")).isEqualTo("say \"hi\"\nnewline");
    }

    @Test
    void manySpansAreSentInBatches() throws Exception {
        String endpoint = startCollector();
        Tracer tracer = Tracer.recording(new RecordingExporter(), 1.0);
        try (OtlpHttpExporter exporter = new OtlpHttpExporter(endpoint, "svc", null, 1000, 10, 20)) {
            for (int i = 0; i < 95; i++) {
                Span s = tracer.startServer("s" + i, null);
                s.end();
                exporter.export(s);
            }
            waitFor(() -> exporter.exported() == 95);
            assertThat(exporter.exported()).isEqualTo(95);
        }
        assertThat(bodies.size()).isBetween(10, 95);
        for (String b : bodies) {
            assertThat(b).doesNotContain("service.instance.id");
        }
    }

    @Test
    void aCollectorThatIsDownLosesSpansButNeverBlocksOrThrows() throws Exception {
        Tracer tracer = Tracer.recording(new RecordingExporter(), 1.0);
        Span s = tracer.startServer("s", null);
        s.end();
        // nothing listens on port 9 (discard) or the closed port below
        try (OtlpHttpExporter exporter = new OtlpHttpExporter("http://localhost:1", "svc", null, 100, 10, 20)) {
            long start = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                exporter.export(s);
            }
            long ms = (System.nanoTime() - start) / 1_000_000;
            waitFor(() -> exporter.failedBatches() > 0);

            assertThat(ms).as("export() must return at once").isLessThan(200);
            assertThat(exporter.failedBatches()).isGreaterThan(0);
            assertThat(exporter.exported()).isZero();
        }
    }

    @Test
    void anErrorStatusFromTheCollectorCountsAsALostBatch() throws Exception {
        status = 500;
        String endpoint = startCollector();
        Tracer tracer = Tracer.recording(new RecordingExporter(), 1.0);
        Span s = tracer.startServer("s", null);
        s.end();
        try (OtlpHttpExporter exporter = new OtlpHttpExporter(endpoint, "svc", null, 100, 10, 20)) {
            exporter.export(s);
            waitFor(() -> exporter.failedBatches() == 1);

            assertThat(exporter.failedBatches()).isEqualTo(1);
            assertThat(exporter.dropped()).isEqualTo(1);
            assertThat(exporter.exported()).isZero();
        }
    }

    @Test
    void aFullQueueDropsTheNewSpanAndCountsIt() throws Exception {
        // a collector that never answers keeps the sender busy, so the tiny queue fills up
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/", ex -> {
            try {
                release.await(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        Tracer tracer = Tracer.recording(new RecordingExporter(), 1.0);
        Span s = tracer.startServer("s", null);
        s.end();
        try (OtlpHttpExporter exporter = new OtlpHttpExporter(
                "http://localhost:" + server.getAddress().getPort(), "svc", null, 3, 1, 10)) {
            for (int i = 0; i < 50; i++) {
                exporter.export(s);
            }

            assertThat(exporter.dropped()).isGreaterThan(30);
            release.countDown();
        }
    }

    @Test
    void closingTheExporterSendsWhatIsStillQueued() throws Exception {
        String endpoint = startCollector();
        Tracer tracer = Tracer.recording(new RecordingExporter(), 1.0);
        OtlpHttpExporter exporter = new OtlpHttpExporter(endpoint, "svc", null, 100, 100, 5000);
        for (int i = 0; i < 5; i++) {
            Span s = tracer.startServer("s" + i, null);
            s.end();
            exporter.export(s);
        }

        exporter.close();

        assertThat(exporter.exported()).isEqualTo(5);
    }
}
