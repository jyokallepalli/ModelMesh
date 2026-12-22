package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.api.MetricsController;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.util.MiniJson;
import java.util.LinkedHashMap;
import java.util.Map;

/** Tool "gateway_stats": the same numbers as GET /admin/metrics. Admin keys only. */
public class GatewayStatsTool implements McpTool {
    private final MetricsController metrics;

    public GatewayStatsTool(MetricsController metrics) {
        this.metrics = metrics;
    }

    @Override
    public String name() {
        return "gateway_stats";
    }

    @Override
    public boolean adminOnly() {
        return true;
    }

    @Override
    public Map<String, Object> definition() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "object");
        input.put("additionalProperties", false);
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", name());
        def.put("title", "Gateway statistics");
        def.put("description", "Request counts, cache hit rate, failovers, latency percentiles, token usage "
                + "per tenant and the state of every provider. Needs an admin key.");
        def.put("inputSchema", input);
        def.put("annotations", Map.of("readOnlyHint", true, "openWorldHint", false));
        return def;
    }

    @Override
    public Result call(Map<String, Object> arguments, Caller caller) {
        Map<String, Object> summary = metrics.summary();
        // Go through JSON once so the structured result holds only plain maps, lists and numbers.
        @SuppressWarnings("unchecked")
        Map<String, Object> plain = (Map<String, Object>) MiniJson.parse(MiniJson.write(summary));
        return Result.ok(MiniJson.write(summary), plain);
    }
}
