package com.jyoka.modelmesh.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** The HTTP edge of /mcp: Origin checking and how the status and body are written. */
class McpControllerTest {

    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

    private final McpServer server = new McpServer(List.of(), "T", "1", "i");

    private MockHttpServletResponse post(McpController controller, String body, String origin) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        controller.post(body, null, null, null, origin, new Caller("acme", Role.USER), response);
        return response;
    }

    @Test
    void aRequestWithNoOriginIsServed() throws Exception {
        MockHttpServletResponse response = post(new McpController(server, ""), PING, null);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).contains("\"result\"");
    }

    @Test
    void aBrowserOriginIsRefusedWith403UnlessItIsAllowed() throws Exception {
        McpController closed = new McpController(server, "");
        McpController open = new McpController(server, "http://localhost:3000");

        MockHttpServletResponse refused = post(closed, PING, "http://evil.example");
        MockHttpServletResponse alsoRefused = post(open, PING, "http://evil.example");
        MockHttpServletResponse allowed = post(open, PING, "http://localhost:3000");

        assertThat(refused.getStatus()).isEqualTo(403);
        assertThat(refused.getContentAsString()).contains("Origin not allowed");
        assertThat(alsoRefused.getStatus()).isEqualTo(403);
        assertThat(allowed.getStatus()).isEqualTo(200);
    }

    @Test
    void aNotificationGets202WithNoBody() throws Exception {
        MockHttpServletResponse response = post(new McpController(server, ""),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", null);

        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    void anEmptyBodyIsABadRequestNotAServerError() throws Exception {
        MockHttpServletResponse response = post(new McpController(server, ""), null, null);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("-32700");
    }

    @Test
    void originsAreParsedFromACommaSeparatedSetting() {
        assertThat(McpController.parseOrigins(" http://a , http://b ,, ")).containsExactly("http://a", "http://b");
        assertThat(McpController.parseOrigins(null)).isEmpty();
    }
}
