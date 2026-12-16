package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.util.MiniJson;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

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
 * like any other provider. Note that the gateway's per-attempt timeout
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
    public String chat(ChatRequest request) {
        String body = "{\"model\":" + MiniJson.quote(model)
                + ",\"max_tokens\":" + maxTokens
                + ",\"messages\":[{\"role\":\"user\",\"content\":" + MiniJson.quote(request.prompt()) + "}]}";
        HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/messages"))
                .timeout(Duration.ofSeconds(120))
                .header("content-type", "application/json")
                .header("x-api-key", apiKey)
                .header("anthropic-version", API_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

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
        return parseReply(response.body());
    }

    private String parseReply(String json) {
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
        if (root.get("usage") instanceof Map<?, ?> usage) {
            long in = asLong(usage.get("input_tokens"));
            long out = asLong(usage.get("output_tokens"));
            long micros = Math.round((in * inputUsdPerMTok + out * outputUsdPerMTok)); // $/MTok * tokens = micro-dollars
            metrics.tokensUsed(name, in, out, micros);
        }
        return text.toString();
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
