package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.provider.Provider;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tool "list_providers": which providers the gateway has, their model and circuit breaker state. */
public class ListProvidersTool implements McpTool {
    private final Router router;
    private final CircuitBreakers breakers;

    public ListProvidersTool(Router router, CircuitBreakers breakers) {
        this.router = router;
        this.breakers = breakers;
    }

    @Override
    public String name() {
        return "list_providers";
    }

    @Override
    public Map<String, Object> definition() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "object");
        input.put("additionalProperties", false);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "object");
        item.put("properties", Map.of(
                "name", Map.of("type", "string"),
                "model", Map.of("type", "string"),
                "circuit", Map.of("type", "string"),
                "enabled", Map.of("type", "boolean"),
                "capabilities", Map.of("type", "array", "items", Map.of("type", "string")),
                "maxInputTokens", Map.of("type", "integer"),
                "priority", Map.of("type", "integer"),
                "latencyEwmaMs", Map.of("type", "number")));
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "object");
        output.put("properties", Map.of("providers", Map.of("type", "array", "items", item)));
        output.put("required", List.of("providers"));
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", name());
        def.put("title", "List providers");
        def.put("description", "List the model providers behind the gateway with their model name, "
                + "circuit breaker state (CLOSED is healthy, OPEN is being skipped) capabilities (to use in the chat tool require argument) and recent latency.");
        def.put("inputSchema", input);
        def.put("outputSchema", output);
        def.put("annotations", Map.of("readOnlyHint", true, "openWorldHint", false));
        return def;
    }

    @Override
    public Result call(Map<String, Object> arguments, Caller caller) {
        List<Map<String, Object>> providers = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (Provider provider : router.providers()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            String circuit = breakers.stateOf(provider.name()).name();
            entry.put("name", provider.name());
            entry.put("model", provider.model());
            entry.put("circuit", circuit);
            entry.put("enabled", router.isEnabled(provider.name()));
            entry.put("capabilities", new java.util.TreeSet<>(provider.profile().capabilities()));
            entry.put("maxInputTokens", provider.profile().maxInputTokens());
            entry.put("priority", provider.profile().priority());
            entry.put("latencyEwmaMs", Math.round(router.latencyEwma(provider.name()) * 10) / 10.0);
            providers.add(entry);
            text.append(provider.name()).append(" (model ").append(provider.model()).append(", circuit ")
                    .append(circuit).append(", capabilities ")
                    .append(String.join(",", new java.util.TreeSet<>(provider.profile().capabilities())))
                    .append(router.isEnabled(provider.name()) ? "" : ", switched off").append(")\n");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providers", providers);
        return Result.ok(text.toString().trim(), out);
    }
}
