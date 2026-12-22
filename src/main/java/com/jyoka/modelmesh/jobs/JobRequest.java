package com.jyoka.modelmesh.jobs;

import com.jyoka.modelmesh.util.MiniJson;
import java.util.LinkedHashMap;
import java.util.Map;

/** Everything needed to run the request later: the prompt and the routing headers the client sent. */
public record JobRequest(String prompt, String clientId, String routeBy, String require, String maxCostUsd,
                         String timeoutMs, boolean bypassCache) {

    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prompt", prompt);
        put(m, "clientId", clientId);
        put(m, "routeBy", routeBy);
        put(m, "require", require);
        put(m, "maxCostUsd", maxCostUsd);
        put(m, "timeoutMs", timeoutMs);
        m.put("bypassCache", bypassCache);
        return MiniJson.write(m);
    }

    private static void put(Map<String, Object> m, String key, String value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    public static JobRequest fromJson(String json) {
        Map<?, ?> m = (Map<?, ?>) MiniJson.parse(json);
        return new JobRequest(str(m, "prompt"), str(m, "clientId"), str(m, "routeBy"), str(m, "require"),
                str(m, "maxCostUsd"), str(m, "timeoutMs"), Boolean.TRUE.equals(m.get("bypassCache")));
    }

    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }
}
