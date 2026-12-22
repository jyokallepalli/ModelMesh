package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.util.MiniJson;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A real provider: Anthropic's Messages API. Sends the prompt as one user
 * message and returns the text of the reply. Token counts from the reply are
 * recorded in the metrics, with the cost worked out from the configured
 * prices per million tokens (default 0, so set them from Anthropic's pricing
 * page if you want cost figures).
 *
 * The API key is passed in by the caller (read from an environment variable)
 * and is only ever sent in the x-api-key header; it is never logged or put
 * into an error message. Any HTTP error, timeout or unreadable reply becomes a
 * ProviderException, so retries, failover and the circuit breaker treat Claude
 * like any other provider. The answer comes back in the gateway's common shape
 * ({@link Completion}): text, model, exact token counts and a normalized finish reason.
 * {@link #stream} uses the API's server-sent events (stream:true) and passes each text piece
 * on as it arrives. Note that the gateway's per-attempt timeout
 * (mesh.resilience.timeout-ms, default 1000) is far too short for a real model:
 * raise it to something like 30000 when this provider is on.
 */
public class ClaudeProvider implements Provider {
    static final String API_VERSION = "2023-06-01";

    private final String name;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int maxTokens;
    private final double inputUsdPerMTok;
    private final double outputUsdPerMTok;
    private final double cost;
    private final Metrics metrics;
    private final HttpClient http;

    public ClaudeProvider(String name, String baseUrl, String apiKey, String model, int maxTokens,
                          double inputUsdPerMTok, double outputUsdPerMTok, double cost, Metrics metrics) {
        this.name = name;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.model = model;
        this.maxTokens = maxTokens;
        this.inputUsdPerMTok = inputUsdPerMTok;
        this.outputUsdPerMTok = outputUsdPerMTok;
        this.cost = cost;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.profile = new ProviderProfile(java.util.Set.of("chat"), 0, inputUsdPerMTok, outputUsdPerMTok, 0,
                java.util.Set.of(), 0);
    }

    private volatile ProviderProfile profile = ProviderProfile.DEFAULT;

    @Override
    public ProviderProfile profile() {
        return profile;
    }

    public void setProfile(ProviderProfile profile) {
        this.profile = profile;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public double costPerRequest() {
        return cost;
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public String chat(ChatRequest request) {
        return complete(request).text();
    }

    @Override
    public Completion complete(ChatRequest request) {
        HttpRequest httpRequest = messageRequest(request, false);
        HttpResponse<String> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(name + " call interrupted");
        } catch (IOException e) {
            throw new ProviderException(name + " is unreachable: " + e.getClass().getSimpleName());
        }

        int status = response.statusCode();
        if (status != 200) {
            throw new ProviderException(name + " returned HTTP " + status + describe(response.body()));
        }
        return parseReply(response.body(), request);
    }

    /**
     * Streams the answer with the Messages API's server-sent events. Each text_delta is passed to
     * onDelta at once. The events used: message_start (input tokens, model), content_block_delta
     * (text), message_delta (finish reason, output tokens), message_stop (done) and error. A stream
     * that ends without message_stop is an error, so a cut connection is never mistaken for a
     * complete answer.
     */
    @Override
    public Completion stream(ChatRequest request, Consumer<String> onDelta) {
        HttpRequest httpRequest = messageRequest(request, true);
        HttpResponse<Stream<String>> response;
        try {
            response = http.send(httpRequest, HttpResponse.BodyHandlers.ofLines());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(name + " call interrupted");
        } catch (IOException e) {
            throw new ProviderException(name + " is unreachable: " + e.getClass().getSimpleName());
        }

        try (Stream<String> lines = response.body()) {
            int status = response.statusCode();
            if (status != 200) {
                String body = lines.limit(50).collect(Collectors.joining("\n"));
                throw new ProviderException(name + " returned HTTP " + status + describe(body));
            }
            return readStream(lines.iterator(), request, onDelta);
        } catch (UncheckedIOException e) {
            throw new ProviderException(name + " stream broke: " + e.getCause().getClass().getSimpleName());
        }
    }

    private Completion readStream(Iterator<String> lines, ChatRequest request, Consumer<String> onDelta) {
        StringBuilder text = new StringBuilder();
        long inputTokens = 0;
        long outputTokens = 0;
        String modelName = model;
        String stopReason = null;
        boolean finished = false;
        boolean sawUsage = false;

        while (lines.hasNext() && !finished) {
            if (Thread.currentThread().isInterrupted()) {
                throw new ProviderException(name + " stream interrupted");
            }
            String line = lines.next();
            if (!line.startsWith("data:")) {
                continue; // "event:" lines, blank separators and comments carry nothing we need
            }
            String data = line.substring(5).trim();
            if (data.isEmpty()) {
                continue;
            }
            Map<?, ?> event;
            try {
                event = (Map<?, ?>) MiniJson.parse(data);
            } catch (RuntimeException e) {
                throw new ProviderException(name + " sent an unreadable stream event");
            }
            Object type = event.get("type");
            if ("message_start".equals(type) && event.get("message") instanceof Map<?, ?> message) {
                if (message.get("model") instanceof String m && !m.isBlank()) {
                    modelName = m;
                }
                if (message.get("usage") instanceof Map<?, ?> usage) {
                    inputTokens = asLong(usage.get("input_tokens"));
                    outputTokens = Math.max(outputTokens, asLong(usage.get("output_tokens")));
                    sawUsage = true;
                }
            } else if ("content_block_delta".equals(type) && event.get("delta") instanceof Map<?, ?> delta) {
                if ("text_delta".equals(delta.get("type")) && delta.get("text") instanceof String piece
                        && !piece.isEmpty()) {
                    text.append(piece);
                    onDelta.accept(piece);
                }
            } else if ("message_delta".equals(type)) {
                if (event.get("delta") instanceof Map<?, ?> delta && delta.get("stop_reason") instanceof String reason) {
                    stopReason = reason;
                }
                if (event.get("usage") instanceof Map<?, ?> usage) {
                    outputTokens = Math.max(outputTokens, asLong(usage.get("output_tokens")));
                    if (asLong(usage.get("input_tokens")) > 0) {
                        inputTokens = asLong(usage.get("input_tokens"));
                    }
                    sawUsage = true;
                }
            } else if ("message_stop".equals(type)) {
                finished = true;
            } else if ("error".equals(type)) {
                String message = event.get("error") instanceof Map<?, ?> error && error.get("message") instanceof String m
                        ? ": " + (m.length() > 200 ? m.substring(0, 200) + "..." : m) : "";
                throw new ProviderException(name + " stream error" + message);
            }
        }

        if (!finished) {
            throw new ProviderException(name + " stream ended before the answer was complete");
        }
        if (text.isEmpty()) {
            throw new ProviderException(name + " sent a reply with no text");
        }
        Usage usage = sawUsage ? new Usage(inputTokens, outputTokens, false)
                : new Usage(Usage.estimateTokens(request.prompt()), Usage.estimateTokens(text.toString()), true);
        recordUsage(usage);
        return new Completion(text.toString(), modelName, usage, FinishReason.normalize(stopReason));
    }

    private HttpRequest messageRequest(ChatRequest request, boolean stream) {
        String body = "{\"model\":" + MiniJson.quote(model)
                + ",\"max_tokens\":" + maxTokens
                + (stream ? ",\"stream\":true" : "")
                + ",\"messages\":[{\"role\":\"user\",\"content\":" + MiniJson.quote(request.prompt()) + "}]}";
        return HttpRequest.newBuilder(URI.create(baseUrl + "/v1/messages"))
                .timeout(Duration.ofSeconds(120))
                .header("content-type", "application/json")
                .header("x-api-key", apiKey)
                .header("anthropic-version", API_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private Completion parseReply(String json, ChatRequest request) {
        Map<?, ?> root;
        try {
            root = (Map<?, ?>) MiniJson.parse(json);
        } catch (RuntimeException e) {
            throw new ProviderException(name + " sent an unreadable reply");
        }
        StringBuilder text = new StringBuilder();
        if (root.get("content") instanceof List<?> blocks) {
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> b && "text".equals(b.get("type")) && b.get("text") instanceof String t) {
                    text.append(t);
                }
            }
        }
        if (text.isEmpty()) {
            throw new ProviderException(name + " sent a reply with no text");
        }
        Usage usage;
        if (root.get("usage") instanceof Map<?, ?> reported) {
            usage = new Usage(asLong(reported.get("input_tokens")), asLong(reported.get("output_tokens")), false);
            recordUsage(usage);
        } else {
            usage = new Usage(Usage.estimateTokens(request.prompt()), Usage.estimateTokens(text.toString()), true);
        }
        String modelName = root.get("model") instanceof String m && !m.isBlank() ? m : model;
        String stopReason = root.get("stop_reason") instanceof String r ? r : null;
        return new Completion(text.toString(), modelName, usage, FinishReason.normalize(stopReason));
    }

    /** Adds exact token counts and their cost to the metrics. Estimates are never recorded here. */
    private void recordUsage(Usage usage) {
        if (usage.estimated()) {
            return;
        }
        long micros = Math.round(usage.inputTokens() * inputUsdPerMTok + usage.outputTokens() * outputUsdPerMTok); // $/MTok * tokens = micro-dollars
        metrics.tokensUsed(name, usage.inputTokens(), usage.outputTokens(), micros);
    }

    /** The API's error message, when it sends one (never the request, never the key). */
    private static String describe(String body) {
        try {
            if (MiniJson.parse(body) instanceof Map<?, ?> root && root.get("error") instanceof Map<?, ?> error
                    && error.get("message") instanceof String message) {
                String shortMessage = message.length() > 200 ? message.substring(0, 200) + "..." : message;
                return ": " + shortMessage;
            }
        } catch (RuntimeException ignored) {
            // not JSON: say nothing more
        }
        return "";
    }

    private static long asLong(Object value) {
        return value instanceof Number n ? n.longValue() : 0;
    }
}
