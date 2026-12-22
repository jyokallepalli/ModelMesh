package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.security.Caller;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Conditional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The MCP endpoint: POST /mcp. GET and DELETE get 405 from Spring, which is what the current spec
 * asks for (there is no standalone stream and no session to end). Authentication is the same API
 * key filter as everywhere else, so the caller's tenant and role apply to every tool call.
 */
@RestController
@Conditional(McpEnabledCondition.class)
public class McpController {
    private final McpServer server;
    private final Set<String> allowedOrigins;

    /** @param allowedOrigins mesh.mcp.allowed-origins: browser origins that may call /mcp, comma separated */
    public McpController(McpServer server, @Value("${mesh.mcp.allowed-origins:}") String allowedOrigins) {
        this.server = server;
        this.allowedOrigins = Set.copyOf(parseOrigins(allowedOrigins));
    }

    @PostMapping("/mcp")
    public void post(@RequestBody(required = false) String body,
                     @RequestHeader(value = "MCP-Protocol-Version", required = false) String version,
                     @RequestHeader(value = "Mcp-Method", required = false) String method,
                     @RequestHeader(value = "Mcp-Name", required = false) String name,
                     @RequestHeader(value = "Origin", required = false) String origin,
                     @RequestAttribute(name = Caller.ATTRIBUTE, required = false) Caller caller,
                     HttpServletResponse response) throws IOException {
        McpResponse result = originAllowed(origin)
                ? server.handle(body, version, method, name, caller)
                : new McpResponse(403, "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,"
                        + "\"message\":\"Origin not allowed\"}}");
        response.setStatus(result.status());
        if (result.body() == null) {
            return;
        }
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(result.body());
    }

    /**
     * Browsers always send Origin; command-line clients and MCP clients do not. A request with an
     * Origin that is not in mesh.mcp.allowed-origins is refused, which blocks DNS rebinding attacks
     * from web pages.
     */
    boolean originAllowed(String origin) {
        return origin == null || origin.isBlank() || allowedOrigins.contains(origin.trim());
    }

    public static Set<String> parseOrigins(String csv) {
        Set<String> origins = new LinkedHashSet<>();
        if (csv != null) {
            for (String raw : csv.split(",")) {
                if (!raw.isBlank()) {
                    origins.add(raw.trim());
                }
            }
        }
        return origins;
    }
}
