package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.util.MiniJson;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The MCP protocol on top of JSON-RPC, with no web code in it: give it the request body and the
 * three headers that matter, get back a status and a JSON body.
 *
 * It speaks both eras of Streamable HTTP, stateless and JSON-only (it never opens an SSE stream
 * and never assigns a session):
 *
 *   modern (2026-07-28): every request carries _meta with the protocol version; there is no
 *   initialize. The MCP-Protocol-Version, Mcp-Method and Mcp-Name headers must match the body.
 *
 *   legacy (2025-11-25, 2025-06-18, 2025-03-26): the client sends initialize first. The server
 *   answers it without a session id and treats every later request on its own.
 *
 * Methods: server/discover (modern), initialize (legacy), ping, tools/list, tools/call.
 * Requests with no id are notifications: they are accepted with 202 and nothing is sent back.
 */
public class McpServer {
    public static final String MODERN = "2026-07-28";
    public static final List<String> LEGACY = List.of("2025-11-25", "2025-06-18", "2025-03-26");

    static final String META = "_meta";
    static final String META_VERSION = "io.modelcontextprotocol/protocolVersion";
    static final String META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";

    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;
    static final int HEADER_MISMATCH = -32020;
    static final int UNSUPPORTED_VERSION = -32022;

    private static final Logger log = LoggerFactory.getLogger(McpServer.class);

    private final List<McpTool> tools;
    private final String serverName;
    private final String serverVersion;
    private final String instructions;

    public McpServer(List<McpTool> tools, String serverName, String serverVersion, String instructions) {
        this.tools = List.copyOf(tools);
        this.serverName = serverName;
        this.serverVersion = serverVersion;
        this.instructions = instructions;
    }

    /** All supported protocol versions, newest first. */
    public static List<String> supportedVersions() {
        List<String> all = new ArrayList<>();
        all.add(MODERN);
        all.addAll(LEGACY);
        return all;
    }

    /**
     * @param body             the raw POST body
     * @param versionHeader    value of MCP-Protocol-Version, or null
     * @param methodHeader     value of Mcp-Method, or null
     * @param nameHeader       value of Mcp-Name, or null
     * @param caller           who is calling (null when authentication is off)
     */
    public McpResponse handle(String body, String versionHeader, String methodHeader, String nameHeader,
                              Caller caller) {
        Object parsed;
        try {
            parsed = MiniJson.parse(body == null ? "" : body);
        } catch (RuntimeException e) {
            return error(400, null, PARSE_ERROR, "Parse error: the body is not valid JSON", null);
        }
        if (!(parsed instanceof Map<?, ?> raw)) {
            return error(400, null, INVALID_REQUEST,
                    "Invalid request: send one JSON-RPC message per POST (batches are not supported)", null);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> message = (Map<String, Object>) raw;
        boolean hasId = message.containsKey("id");
        Object id = message.get("id");
        if (!"2.0".equals(message.get("jsonrpc"))) {
            return error(400, hasId ? id : null, INVALID_REQUEST, "Invalid request: jsonrpc must be \"2.0\"", null);
        }
        if (!(message.get("method") instanceof String method)) {
            // A JSON-RPC response (or junk): clients never send those on this transport.
            return error(400, hasId ? id : null, INVALID_REQUEST, "Invalid request: no method", null);
        }
        if (!hasId) {
            return McpResponse.accepted();
        }
        if (!(id instanceof String || id instanceof Double)) {
            return error(400, null, INVALID_REQUEST, "Invalid request: id must be a string or a number", null);
        }

        Map<String, Object> params = message.get("params") instanceof Map<?, ?> p ? cast(p) : Map.of();
        Object metaVersion = params.get(META) instanceof Map<?, ?> meta ? meta.get(META_VERSION) : null;
        try {
            if (metaVersion != null) {
                return modern(id, method, params, String.valueOf(metaVersion), versionHeader, methodHeader,
                        nameHeader, caller);
            }
            return legacy(id, method, params, versionHeader, caller);
        } catch (RuntimeException e) {
            log.warn("MCP request {} failed: {}", method, e.toString());
            return error(200, id, INTERNAL_ERROR, "Internal error", null);
        }
    }

    // ---- modern era -------------------------------------------------------------------------

    private McpResponse modern(Object id, String method, Map<String, Object> params, String version,
                               String versionHeader, String methodHeader, String nameHeader, Caller caller) {
        if (!MODERN.equals(version)) {
            return unsupported(id, version);
        }
        if (versionHeader == null || !versionHeader.equals(version)) {
            return error(400, id, HEADER_MISMATCH, "Header mismatch: MCP-Protocol-Version header is "
                    + (versionHeader == null ? "missing" : "'" + versionHeader + "'")
                    + " but the body says '" + version + "'", null);
        }
        if (methodHeader == null || !methodHeader.equals(method)) {
            return error(400, id, HEADER_MISMATCH, "Header mismatch: Mcp-Method header is "
                    + (methodHeader == null ? "missing" : "'" + methodHeader + "'")
                    + " but the body method is '" + method + "'", null);
        }
        if ("tools/call".equals(method)) {
            Object bodyName = params.get("name");
            String headerName = decodeName(nameHeader);
            if (headerName == null || !headerName.equals(bodyName)) {
                return error(400, id, HEADER_MISMATCH, "Header mismatch: Mcp-Name header is "
                        + (nameHeader == null ? "missing" : "'" + headerName + "'")
                        + " but the body tool name is '" + bodyName + "'", null);
            }
        }
        return switch (method) {
            case "server/discover" -> ok(id, discoverResult(), true);
            case "ping" -> ok(id, new LinkedHashMap<>(), true);
            case "tools/list" -> ok(id, listResult(caller), true);
            case "tools/call" -> callTool(id, params, caller, true);
            default -> error(404, id, METHOD_NOT_FOUND, "Method not found: " + method, null);
        };
    }

    private Map<String, Object> discoverResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("supportedVersions", List.of(MODERN));
        result.put("capabilities", capabilities());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(META_SERVER_INFO, serverInfo());
        result.put(META, meta);
        result.put("instructions", instructions);
        return result;
    }

    // ---- legacy era -------------------------------------------------------------------------

    private McpResponse legacy(Object id, String method, Map<String, Object> params, String versionHeader,
                               Caller caller) {
        if (versionHeader != null && !LEGACY.contains(versionHeader)) {
            if (MODERN.equals(versionHeader)) {
                return error(400, id, INVALID_REQUEST, "Requests for protocol version " + MODERN
                        + " must carry _meta[\"" + META_VERSION + "\"] in params", null);
            }
            return unsupported(id, versionHeader);
        }
        return switch (method) {
            case "initialize" -> ok(id, initializeResult(params), false);
            case "ping" -> ok(id, new LinkedHashMap<>(), false);
            case "tools/list" -> ok(id, listResult(caller), false);
            case "tools/call" -> callTool(id, params, caller, false);
            default -> error(200, id, METHOD_NOT_FOUND, "Method not found: " + method, null);
        };
    }

    private Map<String, Object> initializeResult(Map<String, Object> params) {
        Object asked = params.get("protocolVersion");
        String version = asked instanceof String s && LEGACY.contains(s) ? s : LEGACY.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", version);
        result.put("capabilities", capabilities());
        result.put("serverInfo", serverInfo());
        result.put("instructions", instructions);
        return result;
    }

    // ---- shared -----------------------------------------------------------------------------

    private Map<String, Object> capabilities() {
        Map<String, Object> toolsCapability = new LinkedHashMap<>();
        toolsCapability.put("listChanged", false);
        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", toolsCapability);
        return capabilities;
    }

    private Map<String, Object> serverInfo() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", serverName);
        info.put("version", serverVersion);
        return info;
    }

    private boolean visibleTo(McpTool tool, Caller caller) {
        // With authentication off there is no caller, and /admin is open too.
        return !tool.adminOnly() || caller == null || caller.isAdmin();
    }

    private Map<String, Object> listResult(Caller caller) {
        List<Map<String, Object>> definitions = new ArrayList<>();
        for (McpTool tool : tools) {
            if (visibleTo(tool, caller)) {
                definitions.add(tool.definition());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tools", definitions);
        return result;
    }

    private McpResponse callTool(Object id, Map<String, Object> params, Caller caller, boolean modern) {
        Object name = params.get("name");
        if (!(name instanceof String toolName)) {
            return error(200, id, INVALID_PARAMS, "Invalid params: name is required", null);
        }
        McpTool tool = tools.stream().filter(t -> t.name().equals(toolName)).findFirst().orElse(null);
        if (tool == null || !visibleTo(tool, caller)) {
            // A tool the caller may not see is reported exactly like one that does not exist.
            return error(200, id, INVALID_PARAMS, "Unknown tool: " + toolName, null);
        }
        Map<String, Object> arguments = params.get("arguments") instanceof Map<?, ?> a ? cast(a) : Map.of();
        McpTool.Result outcome;
        try {
            outcome = tool.call(arguments, caller);
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed: {}", toolName, e.toString());
            outcome = McpTool.Result.failure("The tool failed unexpectedly.");
        }
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("type", "text");
        text.put("text", outcome.text());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(text));
        if (outcome.structured() != null) {
            result.put("structuredContent", outcome.structured());
        }
        result.put("isError", outcome.error());
        return ok(id, result, modern);
    }

    private McpResponse unsupported(Object id, String requested) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("supported", supportedVersions());
        data.put("requested", requested);
        return error(400, id, UNSUPPORTED_VERSION, "Unsupported protocol version", data);
    }

    /** Mcp-Name may be sent as =?base64?...?= when it holds characters a header cannot carry. */
    static String decodeName(String header) {
        if (header == null) {
            return null;
        }
        if (header.startsWith("=?base64?") && header.endsWith("?=") && header.length() >= 11) {
            try {
                String encoded = header.substring("=?base64?".length(), header.length() - 2);
                return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        return header;
    }

    private static McpResponse ok(Object id, Map<String, Object> result, boolean modern) {
        Map<String, Object> shaped = new LinkedHashMap<>();
        if (modern) {
            shaped.put("resultType", "complete");
        }
        shaped.putAll(result);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put("result", shaped);
        return new McpResponse(200, MiniJson.write(envelope));
    }

    static McpResponse error(int status, Object id, int code, String message, Object data) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        if (data != null) {
            error.put("data", data);
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put("error", error);
        return new McpResponse(status, MiniJson.write(envelope));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }
}
