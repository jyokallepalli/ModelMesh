package com.jyoka.modelmesh.api;

import com.jyoka.modelmesh.provider.Usage;
import com.jyoka.modelmesh.util.MiniJson;
import java.util.LinkedHashMap;
import java.util.Map;

/** A chat answer as JSON text, to store it (idempotency keys, job results) and read it back unchanged. */
public final class ChatResponseCodec {
    private ChatResponseCodec() {
    }

    public static Map<String, Object> toMap(ChatResponse r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("text", r.text());
        m.put("provider", r.provider());
        m.put("latencyMs", r.latencyMs());
        m.put("attempts", r.attempts());
        m.put("failovers", r.failovers());
        m.put("cache", r.cache());
        m.put("model", r.model());
        Usage u = r.usage() == null ? Usage.NONE : r.usage();
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("inputTokens", u.inputTokens());
        usage.put("outputTokens", u.outputTokens());
        usage.put("estimated", u.estimated());
        m.put("usage", usage);
        m.put("finishReason", r.finishReason());
        m.put("costUsd", r.costUsd());
        return m;
    }

    public static String toJson(ChatResponse r) {
        return MiniJson.write(toMap(r));
    }

    public static ChatResponse fromJson(String json) {
        Map<?, ?> m = (Map<?, ?>) MiniJson.parse(json);
        Map<?, ?> usage = m.get("usage") instanceof Map<?, ?> u ? u : Map.of();
        return new ChatResponse(str(m, "text"), str(m, "provider"), num(m, "latencyMs"), (int) num(m, "attempts"),
                (int) num(m, "failovers"), str(m, "cache"), str(m, "model"),
                new Usage(num(usage, "inputTokens"), num(usage, "outputTokens"),
                        Boolean.TRUE.equals(usage.get("estimated"))),
                str(m, "finishReason"), dbl(m, "costUsd"));
    }

    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }

    private static long num(Map<?, ?> m, String key) {
        return m.get(key) instanceof Number n ? n.longValue() : 0;
    }

    private static double dbl(Map<?, ?> m, String key) {
        return m.get(key) instanceof Number n ? n.doubleValue() : 0.0;
    }
}
