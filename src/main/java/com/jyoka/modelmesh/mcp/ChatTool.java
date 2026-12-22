package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.api.ApiExceptionHandler;
import com.jyoka.modelmesh.api.ChatRequest;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.routing.RouteOptions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Tool "chat": sends a prompt through the whole gateway (rate limit, cache, routing, failover). */
public class ChatTool implements McpTool {
    private final ChatService service;

    public ChatTool(ChatService service) {
        this.service = service;
    }

    @Override
    public String name() {
        return "chat";
    }

    @Override
    public Map<String, Object> definition() {
        Map<String, Object> prompt = new LinkedHashMap<>();
        prompt.put("type", "string");
        prompt.put("description", "The question or instruction to send to a model.");
        Map<String, Object> routeBy = new LinkedHashMap<>();
        routeBy.put("type", "string");
        routeBy.put("enum", List.of("cost", "latency"));
        routeBy.put("description", "Optional. Prefer the cheapest or the fastest provider for this request.");
        Map<String, Object> bypass = new LinkedHashMap<>();
        bypass.put("type", "boolean");
        bypass.put("description", "Optional. Skip the response cache and ask a provider again.");
        Map<String, Object> require = new LinkedHashMap<>();
        require.put("type", "array");
        require.put("items", Map.of("type", "string"));
        require.put("description", "Optional. Capabilities the answering provider must have, such as "
                + "\"reasoning\" or \"long-context\". Use list_providers to see what exists.");
        Map<String, Object> maxCost = new LinkedHashMap<>();
        maxCost.put("type", "number");
        maxCost.put("exclusiveMinimum", 0);
        maxCost.put("description", "Optional. Largest estimated cost in US dollars; dearer providers are skipped.");
        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("type", "integer");
        timeout.put("minimum", 1);
        timeout.put("description", "Optional. Deadline in milliseconds for the whole request, retries included.");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("prompt", prompt);
        properties.put("require", require);
        properties.put("max_cost_usd", maxCost);
        properties.put("timeout_ms", timeout);
        properties.put("route_by", routeBy);
        properties.put("bypass_cache", bypass);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "object");
        input.put("properties", properties);
        input.put("required", List.of("prompt"));
        input.put("additionalProperties", false);

        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("type", "object");
        usage.put("properties", Map.of(
                "inputTokens", Map.of("type", "integer"),
                "outputTokens", Map.of("type", "integer"),
                "estimated", Map.of("type", "boolean")));
        Map<String, Object> outProps = new LinkedHashMap<>();
        outProps.put("text", Map.of("type", "string"));
        outProps.put("provider", Map.of("type", "string"));
        outProps.put("model", Map.of("type", "string"));
        outProps.put("finishReason", Map.of("type", "string"));
        outProps.put("cache", Map.of("type", "string"));
        outProps.put("attempts", Map.of("type", "integer"));
        outProps.put("failovers", Map.of("type", "integer"));
        outProps.put("costUsd", Map.of("type", "number"));
        outProps.put("usage", usage);
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "object");
        output.put("properties", outProps);
        output.put("required", List.of("text", "provider", "cache"));

        Map<String, Object> annotations = new LinkedHashMap<>();
        annotations.put("readOnlyHint", false);
        annotations.put("idempotentHint", false);
        annotations.put("openWorldHint", true);

        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", name());
        def.put("title", "Ask a model");
        def.put("description", "Send a prompt to a language model through the ModelMesh gateway. The gateway "
                + "picks a provider, retries and fails over, caches answers and enforces rate limits. "
                + "Returns the answer text plus which provider and model answered and the token usage.");
        def.put("inputSchema", input);
        def.put("outputSchema", output);
        def.put("annotations", annotations);
        return def;
    }

    @Override
    public Result call(Map<String, Object> arguments, Caller caller) {
        Object prompt = arguments.get("prompt");
        if (!(prompt instanceof String text) || text.isBlank()) {
            return Result.failure("The argument 'prompt' is required and must be a non-empty string.");
        }
        String routeBy = null;
        Object route = arguments.get("route_by");
        if (route != null) {
            String value = String.valueOf(route).trim().toLowerCase(Locale.ROOT);
            if (!value.equals("cost") && !value.equals("latency")) {
                return Result.failure("The argument 'route_by' must be \"cost\" or \"latency\".");
            }
            routeBy = value;
        }
        Object bypassValue = arguments.get("bypass_cache");
        if (bypassValue != null && !(bypassValue instanceof Boolean)) {
            return Result.failure("The argument 'bypass_cache' must be true or false.");
        }
        boolean bypass = Boolean.TRUE.equals(bypassValue);
        String require = null;
        Object requireValue = arguments.get("require");
        if (requireValue instanceof List<?> items) {
            List<String> names = new ArrayList<>();
            for (Object item : items) {
                if (!(item instanceof String name)) {
                    return Result.failure("The argument 'require' must be a list of strings.");
                }
                names.add(name);
            }
            require = String.join(",", names);
        } else if (requireValue != null) {
            return Result.failure("The argument 'require' must be a list of strings.");
        }
        Object maxCostValue = arguments.get("max_cost_usd");
        if (maxCostValue != null && !(maxCostValue instanceof Number)) {
            return Result.failure("The argument 'max_cost_usd' must be a number.");
        }
        Object timeoutValue = arguments.get("timeout_ms");
        if (timeoutValue != null && !(timeoutValue instanceof Number)) {
            return Result.failure("The argument 'timeout_ms' must be a whole number of milliseconds.");
        }
        String tenant = caller == null ? null : caller.tenant();

        ChatService.ChatResult result;
        try {
            RouteOptions options = RouteOptions.fromHeaders(routeBy, require,
                    maxCostValue == null ? null : maxCostValue.toString(),
                    timeoutValue == null ? null : plain(timeoutValue), tenant);
            result = service.ask(new ChatRequest(text, null), options, bypass);
        } catch (RuntimeException e) {
            ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(e);
            if (rendered == null) {
                throw e;
            }
            String hint = rendered.retryAfterSeconds() > 0
                    ? " Try again in " + rendered.retryAfterSeconds() + " s." : "";
            String message = rendered.message().replace("X-Timeout-Ms", "timeout_ms")
                    .replace("X-Max-Cost-Usd", "max_cost_usd").replace("X-Require", "require");
            return Result.failure(rendered.code() + ": " + message + hint);
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("inputTokens", result.usage().inputTokens());
        usage.put("outputTokens", result.usage().outputTokens());
        usage.put("estimated", result.usage().estimated());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("text", result.text());
        out.put("provider", result.provider());
        out.put("model", result.model());
        out.put("finishReason", String.valueOf(result.finishReason()).toLowerCase(Locale.ROOT));
        out.put("cache", result.cache());
        out.put("attempts", result.attempts());
        out.put("failovers", result.failovers());
        out.put("costUsd", result.costUsd());
        out.put("usage", usage);
        return Result.ok(result.text(), out);
    }

    /** 800 and 800.0 are the same whole number in JSON; 800.5 is passed on as is and rejected as invalid. */
    private static String plain(Object number) {
        if (number instanceof Double d && d == Math.rint(d) && !Double.isInfinite(d)) {
            return String.valueOf(d.longValue());
        }
        return number.toString();
    }
}
