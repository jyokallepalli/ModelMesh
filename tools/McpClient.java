import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small MCP client for the ModelMesh gateway: finds out what the server offers, lists its tools
 * and calls them. It speaks both eras of Streamable HTTP: it tries the current protocol
 * (2026-07-28, every request carries its version) and falls back to the older initialize handshake
 * when the server answers with something that is not a current-protocol error. --legacy forces it.
 *
 *   java tools/McpClient.java demo
 *   java tools/McpClient.java discover
 *   java tools/McpClient.java tools
 *   java tools/McpClient.java call list_providers
 *   java tools/McpClient.java call chat prompt="why is the sky blue" route_by=cost bypass_cache=true
 *   java tools/McpClient.java call chat prompt="think about it" require=reasoning timeout_ms=800 max_cost_usd=0.01
 *
 * Options (before the command): --url=http://localhost:8080/mcp  --api-key=KEY  --legacy
 * Values in key=value pairs: true/false, whole numbers and decimals are sent as JSON booleans and
 * numbers, anything else as a string. require=a,b is sent as a list.
 */
public class McpClient {
    static final String MODERN = "2026-07-28";
    static final String LEGACY = "2025-11-25";

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final String url;
    final String apiKey;
    boolean legacy;
    int nextId = 1;

    McpClient(String url, String apiKey, boolean legacy) {
        this.url = url;
        this.apiKey = apiKey;
        this.legacy = legacy;
    }

    public static void main(String[] args) throws Exception {
        String url = "http://localhost:8080/mcp";
        String apiKey = null;
        boolean legacy = false;
        List<String> rest = new ArrayList<>();
        for (String arg : args) {
            if (arg.startsWith("--url=")) {
                url = arg.substring(6);
            } else if (arg.startsWith("--api-key=")) {
                apiKey = arg.substring(10);
            } else if (arg.equals("--legacy")) {
                legacy = true;
            } else {
                rest.add(arg);
            }
        }
        if (rest.isEmpty()) {
            System.out.println("usage: java tools/McpClient.java [--url=... --api-key=... --legacy] "
                    + "demo | discover | tools | call TOOL [key=value ...]");
            System.exit(1);
        }
        McpClient client = new McpClient(url, apiKey, legacy);
        try {
            switch (rest.get(0)) {
                case "demo" -> client.demo();
                case "discover" -> client.discover();
                case "tools" -> client.listTools();
                case "call" -> {
                    if (rest.size() < 2) {
                        System.out.println("call needs a tool name, for example: call list_providers");
                        System.exit(1);
                    }
                    client.callTool(rest.get(1), parseArguments(rest.subList(2, rest.size())));
                }
                default -> {
                    System.out.println("unknown command: " + rest.get(0));
                    System.exit(1);
                }
            }
        } catch (McpException e) {
            System.out.println("error: " + e.getMessage());
            System.exit(2);
        }
    }

    // ---- commands ---------------------------------------------------------------------------

    void demo() throws Exception {
        discover();
        System.out.println();
        List<Object> tools = listTools();
        System.out.println();
        boolean hasProviders = tools.stream().anyMatch(t -> "list_providers".equals(((Map<?, ?>) t).get("name")));
        if (hasProviders) {
            callTool("list_providers", new LinkedHashMap<>());
            System.out.println();
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("prompt", "Explain in one sentence why gateways sit in front of model providers.");
        args.put("bypass_cache", true);
        callTool("chat", args);
    }

    void discover() throws Exception {
        if (!legacy) {
            Reply reply = post("server/discover", null, new LinkedHashMap<>());
            if (reply.isModernError() || reply.status == 200) {
                reply.requireOk();
                Map<?, ?> result = reply.result();
                Map<?, ?> info = (Map<?, ?>) ((Map<?, ?>) result.get("_meta")).get("io.modelcontextprotocol/serverInfo");
                System.out.println("server:    " + info.get("name") + " " + info.get("version") + " (protocol "
                        + MODERN + ", no session)");
                System.out.println("versions:  " + result.get("supportedVersions"));
                System.out.println("tools:     " + ((Map<?, ?>) result.get("capabilities")).containsKey("tools"));
                if (result.get("instructions") != null) {
                    System.out.println("hint:      " + result.get("instructions"));
                }
                return;
            }
            System.out.println("(server did not answer the current protocol, status " + reply.status
                    + "; falling back to initialize)");
            legacy = true;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("protocolVersion", LEGACY);
        params.put("capabilities", new LinkedHashMap<>());
        params.put("clientInfo", Map.of("name", "ModelMesh McpClient", "version", "1"));
        Reply reply = post("initialize", null, params);
        reply.requireOk();
        Map<?, ?> result = reply.result();
        Map<?, ?> info = (Map<?, ?>) result.get("serverInfo");
        System.out.println("server:    " + info.get("name") + " " + info.get("version") + " (protocol "
                + result.get("protocolVersion") + ", legacy handshake)");
        System.out.println("tools:     " + ((Map<?, ?>) result.get("capabilities")).containsKey("tools"));
        if (result.get("instructions") != null) {
            System.out.println("hint:      " + result.get("instructions"));
        }
        // The spec asks the client to confirm with this notification; the server answers 202.
        notifyInitialized();
    }

    List<Object> listTools() throws Exception {
        Reply reply = post("tools/list", null, new LinkedHashMap<>());
        reply.requireOk();
        List<Object> tools = new ArrayList<>((List<?>) reply.result().get("tools"));
        System.out.println("tools (" + tools.size() + "):");
        for (Object t : tools) {
            Map<?, ?> tool = (Map<?, ?>) t;
            System.out.println("  " + tool.get("name") + "  " + oneLine(String.valueOf(tool.get("description")), 90));
            Object schema = tool.get("inputSchema");
            if (schema instanceof Map<?, ?> s && s.get("properties") instanceof Map<?, ?> props && !props.isEmpty()) {
                List<?> required = s.get("required") instanceof List<?> r ? r : List.of();
                for (Map.Entry<?, ?> p : props.entrySet()) {
                    String type = String.valueOf(((Map<?, ?>) p.getValue()).get("type"));
                    System.out.println("      " + p.getKey() + " (" + type + (required.contains(p.getKey()) ? ", required" : "") + ")");
                }
            }
        }
        return tools;
    }

    void callTool(String name, Map<String, Object> arguments) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments);
        long start = System.nanoTime();
        Reply reply = post("tools/call", name, params);
        long ms = (System.nanoTime() - start) / 1_000_000;
        reply.requireOk();
        Map<?, ?> result = reply.result();
        boolean isError = Boolean.TRUE.equals(result.get("isError"));
        System.out.println("call " + name + (isError ? " -> TOOL ERROR" : " -> ok") + " (" + ms + " ms)");
        for (Object c : (List<?>) result.get("content")) {
            Map<?, ?> content = (Map<?, ?>) c;
            if ("text".equals(content.get("type"))) {
                System.out.println("  " + String.valueOf(content.get("text")).replace("\n", "\n  "));
            }
        }
        if (!isError && result.get("structuredContent") instanceof Map<?, ?> structured && !structured.isEmpty()
                && !"gateway_stats".equals(name)) {
            System.out.println("  structured: " + compact(structured));
        }
    }

    // ---- protocol ---------------------------------------------------------------------------

    void notifyInitialized() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
        HttpResponse<String> response = http.send(request(body, null, null).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 202) {
            System.out.println("(server answered the initialized notification with " + response.statusCode() + ")");
        }
    }

    Reply post(String method, String name, Map<String, Object> params) throws Exception {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", nextId++);
        message.put("method", method);
        Map<String, Object> sent = new LinkedHashMap<>(params);
        if (!legacy) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("io.modelcontextprotocol/protocolVersion", MODERN);
            meta.put("io.modelcontextprotocol/clientInfo", Map.of("name", "ModelMesh McpClient", "version", "1"));
            meta.put("io.modelcontextprotocol/clientCapabilities", new LinkedHashMap<>());
            sent.put("_meta", meta);
        }
        if (!legacy || !sent.isEmpty()) {
            message.put("params", sent);
        }
        HttpRequest.Builder builder = request(Json.write(message), legacy ? null : method, legacy ? null : name);
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String body = response.body();
        String type = response.headers().firstValue("Content-Type").orElse("");
        if (type.startsWith("text/event-stream")) {
            body = lastEventData(body);
        }
        return new Reply(response.statusCode(), body);
    }

    HttpRequest.Builder request(String body, String method, String name) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (!legacy) {
            b.header("MCP-Protocol-Version", MODERN);
            if (method != null) {
                b.header("Mcp-Method", method);
            }
            if (name != null) {
                b.header("Mcp-Name", headerSafe(name));
            }
        } else {
            b.header("MCP-Protocol-Version", LEGACY);
        }
        if (apiKey != null && !apiKey.isBlank()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        return b;
    }

    /** Plain visible-ASCII values go as they are; anything else as =?base64?...?= (and so does a value that looks like that sentinel). */
    static String headerSafe(String value) {
        boolean plain = !value.isEmpty() && value.chars().allMatch(c -> c >= 0x20 && c <= 0x7e)
                && !value.startsWith(" ") && !value.endsWith(" ")
                && !(value.startsWith("=?base64?") && value.endsWith("?="));
        return plain ? value
                : "=?base64?" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
    }

    static String lastEventData(String sse) {
        String last = sse;
        StringBuilder data = new StringBuilder();
        for (String line : sse.split("\r?\n")) {
            if (line.startsWith("data:")) {
                data.append(line.substring(5).trim());
            } else if (line.isEmpty() && data.length() > 0) {
                last = data.toString();
                data.setLength(0);
            }
        }
        return data.length() > 0 ? data.toString() : last;
    }

    class Reply {
        final int status;
        final Map<?, ?> json;

        Reply(int status, String body) {
            this.status = status;
            Map<?, ?> parsed = null;
            try {
                if (body != null && !body.isBlank() && Json.parse(body) instanceof Map<?, ?> m) {
                    parsed = m;
                }
            } catch (RuntimeException ignored) {
                // not JSON: left null
            }
            this.json = parsed;
        }

        Map<?, ?> error() {
            return json != null && json.get("error") instanceof Map<?, ?> e ? e : null;
        }

        /** Codes only a server speaking the current protocol uses: header mismatch, unsupported version, method not found with 404. */
        boolean isModernError() {
            Map<?, ?> e = error();
            if (e == null || !(e.get("code") instanceof Double code)) {
                return false;
            }
            return code == -32020 || code == -32022 || (status == 404 && code == -32601);
        }

        Map<?, ?> result() {
            return (Map<?, ?>) json.get("result");
        }

        void requireOk() {
            Map<?, ?> e = error();
            if (e != null) {
                throw new McpException("server returned error " + format(e.get("code")) + ": " + e.get("message")
                        + (e.get("data") != null ? " " + compact(e.get("data")) : "") + " (HTTP " + status + ")");
            }
            if (status == 401) {
                throw new McpException("HTTP 401: the gateway needs an API key (use --api-key=...)");
            }
            if (status == 403) {
                throw new McpException("HTTP 403: this key is not allowed to do that");
            }
            if (status != 200 || json == null || !json.containsKey("result")) {
                throw new McpException("unexpected reply: HTTP " + status);
            }
        }
    }

    static class McpException extends RuntimeException {
        McpException(String message) {
            super(message);
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    static Map<String, Object> parseArguments(List<String> pairs) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new McpException("arguments look like key=value, got: " + pair);
            }
            String value = pair.substring(eq + 1);
            Object parsed = value;
            if (value.equals("true") || value.equals("false")) {
                parsed = Boolean.valueOf(value);
            } else if (value.matches("-?\\d{1,15}")) {
                parsed = Long.valueOf(value);
            } else if (value.matches("-?\\d{1,15}\\.\\d{1,15}")) {
                parsed = Double.valueOf(value);
            }
            if (pair.substring(0, eq).equals("require")) {
                parsed = List.of(value.split("\\s*,\\s*"));
            }
            arguments.put(pair.substring(0, eq), parsed);
        }
        return arguments;
    }

    static String format(Object code) {
        return code instanceof Double d && d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(code);
    }

    static String oneLine(String text, int max) {
        String flat = text.replace("\n", " ");
        return flat.length() > max ? flat.substring(0, max - 3) + "..." : flat;
    }

    static String compact(Object value) {
        return oneLine(Json.write(value), 300);
    }

    /** Just enough JSON for MCP messages: parse to Map/List/String/Double/Boolean/null, write them back. */
    static final class Json {
        private final String s;
        private int pos;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String text) {
            Json p = new Json(text);
            p.space();
            Object v = p.value();
            p.space();
            if (p.pos != p.s.length()) {
                throw new IllegalArgumentException("trailing characters");
            }
            return v;
        }

        static String write(Object v) {
            StringBuilder out = new StringBuilder();
            write(v, out);
            return out.toString();
        }

        private static void write(Object v, StringBuilder out) {
            if (v == null) {
                out.append("null");
            } else if (v instanceof String str) {
                out.append('"');
                for (char c : str.toCharArray()) {
                    switch (c) {
                        case '"' -> out.append("\\\"");
                        case '\\' -> out.append("\\\\");
                        case '\n' -> out.append("\\n");
                        case '\r' -> out.append("\\r");
                        case '\t' -> out.append("\\t");
                        default -> out.append(c < 0x20 ? String.format("\\u%04x", (int) c) : String.valueOf(c));
                    }
                }
                out.append('"');
            } else if (v instanceof Double d) {
                out.append(d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf(d.longValue()) : String.valueOf(d));
            } else if (v instanceof Number || v instanceof Boolean) {
                out.append(v);
            } else if (v instanceof Map<?, ?> m) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    write(String.valueOf(e.getKey()), out);
                    out.append(':');
                    write(e.getValue(), out);
                }
                out.append('}');
            } else if (v instanceof Iterable<?> items) {
                out.append('[');
                boolean first = true;
                for (Object item : items) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    write(item, out);
                }
                out.append(']');
            } else {
                write(v.toString(), out);
            }
        }

        private void space() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private char peek() {
            if (pos >= s.length()) {
                throw new IllegalArgumentException("unexpected end");
            }
            return s.charAt(pos);
        }

        private Object value() {
            char c = peek();
            if (c == '{') {
                Map<String, Object> map = new LinkedHashMap<>();
                pos++;
                space();
                if (peek() == '}') {
                    pos++;
                    return map;
                }
                while (true) {
                    space();
                    String key = string();
                    space();
                    if (peek() != ':') {
                        throw new IllegalArgumentException("expected :");
                    }
                    pos++;
                    space();
                    map.put(key, value());
                    space();
                    char next = peek();
                    pos++;
                    if (next == '}') {
                        return map;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("expected , or }");
                    }
                }
            }
            if (c == '[') {
                List<Object> list = new ArrayList<>();
                pos++;
                space();
                if (peek() == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    space();
                    list.add(value());
                    space();
                    char next = peek();
                    pos++;
                    if (next == ']') {
                        return list;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("expected , or ]");
                    }
                }
            }
            if (c == '"') {
                return string();
            }
            if (s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            if (start == pos) {
                throw new IllegalArgumentException("unexpected character");
            }
            return Double.valueOf(s.substring(start, pos));
        }

        private String string() {
            if (peek() != '"') {
                throw new IllegalArgumentException("expected a string");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (pos >= s.length()) {
                    throw new IllegalArgumentException("unterminated string");
                }
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                char n = s.charAt(pos++);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> sb.append(n);
                }
            }
        }
    }
}
