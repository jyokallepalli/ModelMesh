package com.jyoka.modelmesh.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import com.jyoka.modelmesh.util.MiniJson;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The MCP protocol rules, with fake tools so nothing but the protocol is under test. */
class McpServerTest {

    /** Echoes its "text" argument; fails on "boom"; throws on "crash". */
    static class EchoTool implements McpTool {
        @Override
        public String name() {
            return "echo";
        }

        @Override
        public Map<String, Object> definition() {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("name", "echo");
            def.put("description", "Echo.");
            def.put("inputSchema", Map.of("type", "object"));
            return def;
        }

        @Override
        public Result call(Map<String, Object> arguments, Caller caller) {
            Object text = arguments.get("text");
            if ("crash".equals(text)) {
                throw new IllegalStateException("secret internal detail");
            }
            if ("boom".equals(text)) {
                return Result.failure("that did not work");
            }
            return Result.ok("echo " + text + " for " + (caller == null ? "nobody" : caller.tenant()),
                    Map.of("text", String.valueOf(text)));
        }
    }

    static class SecretTool extends EchoTool {
        @Override
        public String name() {
            return "secret";
        }

        @Override
        public Map<String, Object> definition() {
            Map<String, Object> def = new LinkedHashMap<>(super.definition());
            def.put("name", "secret");
            return def;
        }

        @Override
        public boolean adminOnly() {
            return true;
        }
    }

    private final McpServer server = new McpServer(List.of(new EchoTool(), new SecretTool()),
            "TestServer", "9.9", "Be nice.");
    private static final Caller USER = new Caller("acme", Role.USER);
    private static final Caller ADMIN = new Caller("ops", Role.ADMIN);

    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"t\",\"version\":\"1\"},"
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private static String modernBody(Object id, String method, String extraParams) {
        String params = META + (extraParams == null ? "" : "," + extraParams);
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":{" + params + "}}";
    }

    private McpResponse modern(String method, String extraParams, Caller caller) {
        return server.handle(modernBody(1, method, extraParams), "2026-07-28", method, null, caller);
    }

    private static Map<?, ?> json(McpResponse response) {
        return (Map<?, ?>) MiniJson.parse(response.body());
    }

    private static Map<?, ?> result(McpResponse response) {
        return (Map<?, ?>) json(response).get("result");
    }

    private static Map<?, ?> error(McpResponse response) {
        return (Map<?, ?>) json(response).get("error");
    }

    // ---- modern -----------------------------------------------------------------------------

    @Test
    void discoverReportsVersionCapabilitiesAndServerInfo() {
        McpResponse response = modern("server/discover", null, null);

        assertThat(response.status()).isEqualTo(200);
        Map<?, ?> result = result(response);
        assertThat(result.get("resultType")).isEqualTo("complete");
        assertThat(result.get("supportedVersions")).isEqualTo(List.of("2026-07-28"));
        assertThat(((Map<?, ?>) result.get("capabilities")).containsKey("tools")).isTrue();
        Map<?, ?> info = (Map<?, ?>) ((Map<?, ?>) result.get("_meta")).get("io.modelcontextprotocol/serverInfo");
        assertThat(info.get("name")).isEqualTo("TestServer");
        assertThat(result.get("instructions")).isEqualTo("Be nice.");
    }

    @Test
    void theIdIsEchoedBackAsTheClientWroteIt() {
        McpResponse number = server.handle(modernBody(42, "ping", null), "2026-07-28", "ping", null, null);
        McpResponse text = server.handle(modernBody("\"abc-1\"", "ping", null), "2026-07-28", "ping", null, null);

        assertThat(number.body()).contains("\"id\":42,");
        assertThat(json(text).get("id")).isEqualTo("abc-1");
    }

    @Test
    void toolsListShowsToolsAndHidesAdminToolsFromUsers() {
        List<?> forUser = (List<?>) result(modern("tools/list", null, USER)).get("tools");
        List<?> forAdmin = (List<?>) result(modern("tools/list", null, ADMIN)).get("tools");
        List<?> noAuth = (List<?>) result(modern("tools/list", null, null)).get("tools");

        assertThat(forUser).hasSize(1);
        assertThat(((Map<?, ?>) forUser.get(0)).get("name")).isEqualTo("echo");
        assertThat(forAdmin).hasSize(2);
        assertThat(noAuth).hasSize(2);
    }

    @Test
    void toolsCallReturnsTextAndStructuredContent() {
        McpResponse response = server.handle(
                modernBody(1, "tools/call", "\"name\":\"echo\",\"arguments\":{\"text\":\"hi\"}"),
                "2026-07-28", "tools/call", "echo", USER);

        Map<?, ?> result = result(response);
        assertThat(result.get("isError")).isEqualTo(false);
        Map<?, ?> content = (Map<?, ?>) ((List<?>) result.get("content")).get(0);
        assertThat(content.get("type")).isEqualTo("text");
        assertThat(content.get("text")).isEqualTo("echo hi for acme");
        assertThat(((Map<?, ?>) result.get("structuredContent")).get("text")).isEqualTo("hi");
    }

    @Test
    void aToolFailureIsAResultWithIsErrorNotAProtocolError() {
        McpResponse response = server.handle(
                modernBody(1, "tools/call", "\"name\":\"echo\",\"arguments\":{\"text\":\"boom\"}"),
                "2026-07-28", "tools/call", "echo", USER);

        assertThat(response.status()).isEqualTo(200);
        assertThat(result(response).get("isError")).isEqualTo(true);
        assertThat(json(response).containsKey("error")).isFalse();
    }

    @Test
    void aToolThatThrowsNeverLeaksItsMessage() {
        McpResponse response = server.handle(
                modernBody(1, "tools/call", "\"name\":\"echo\",\"arguments\":{\"text\":\"crash\"}"),
                "2026-07-28", "tools/call", "echo", USER);

        assertThat(result(response).get("isError")).isEqualTo(true);
        assertThat(response.body()).doesNotContain("secret internal detail");
    }

    @Test
    void anUnknownToolAndAnAdminToolForAUserLookTheSame() {
        String missing = "\"name\":\"nope\",\"arguments\":{}";
        String secret = "\"name\":\"secret\",\"arguments\":{\"text\":\"x\"}";

        McpResponse a = server.handle(modernBody(1, "tools/call", missing), "2026-07-28", "tools/call", "nope", USER);
        McpResponse b = server.handle(modernBody(1, "tools/call", secret), "2026-07-28", "tools/call", "secret", USER);
        McpResponse c = server.handle(modernBody(1, "tools/call", secret), "2026-07-28", "tools/call", "secret", ADMIN);

        assertThat(error(a).get("code")).isEqualTo(-32602.0);
        assertThat(error(b).get("code")).isEqualTo(-32602.0);
        assertThat(String.valueOf(error(b).get("message"))).startsWith("Unknown tool");
        assertThat(result(c).get("isError")).isEqualTo(false);
    }

    @Test
    void anUnsupportedVersionIsRefusedWithTheListOfSupportedOnes() {
        String body = modernBody(1, "ping", null).replace("2026-07-28", "1900-01-01");

        McpResponse response = server.handle(body, "1900-01-01", "ping", null, null);

        assertThat(response.status()).isEqualTo(400);
        assertThat(error(response).get("code")).isEqualTo(-32022.0);
        Map<?, ?> data = (Map<?, ?>) error(response).get("data");
        assertThat(data.get("requested")).isEqualTo("1900-01-01");
        assertThat(((List<?>) data.get("supported")).contains("2026-07-28")).isTrue();
    }

    @Test
    void headersThatDisagreeWithTheBodyAreRejectedWith400AndHeaderMismatch() {
        String ping = modernBody(1, "ping", null);
        String call = modernBody(1, "tools/call", "\"name\":\"echo\",\"arguments\":{}");

        McpResponse noVersion = server.handle(ping, null, "ping", null, null);
        McpResponse otherVersion = server.handle(ping, "2025-11-25", "ping", null, null);
        McpResponse noMethod = server.handle(ping, "2026-07-28", null, null, null);
        McpResponse wrongMethod = server.handle(ping, "2026-07-28", "tools/list", null, null);
        McpResponse noName = server.handle(call, "2026-07-28", "tools/call", null, null);
        McpResponse wrongName = server.handle(call, "2026-07-28", "tools/call", "secret", null);

        for (McpResponse r : List.of(noVersion, otherVersion, noMethod, wrongMethod, noName, wrongName)) {
            assertThat(r.status()).isEqualTo(400);
            assertThat(error(r).get("code")).isEqualTo(-32020.0);
        }
    }

    @Test
    void theNameHeaderMayBeBase64EncodedWithTheSentinel() {
        String encoded = "=?base64?" + Base64.getEncoder().encodeToString("echo".getBytes(StandardCharsets.UTF_8)) + "?=";

        McpResponse response = server.handle(
                modernBody(1, "tools/call", "\"name\":\"echo\",\"arguments\":{\"text\":\"x\"}"),
                "2026-07-28", "tools/call", encoded, USER);

        assertThat(response.status()).isEqualTo(200);
        assertThat(McpServer.decodeName("plain")).isEqualTo("plain");
        assertThat(McpServer.decodeName("=?base64?!!!?=")).isNull();
    }

    @Test
    void anUnknownMethodIs404WithMethodNotFoundInTheModernEra() {
        McpResponse response = modern("resources/list", null, null);

        assertThat(response.status()).isEqualTo(404);
        assertThat(error(response).get("code")).isEqualTo(-32601.0);
    }

    // ---- legacy -----------------------------------------------------------------------------

    @Test
    void initializeAgreesOnTheClientsVersionAndAssignsNoSession() {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"old\",\"version\":\"1\"}}}";

        McpResponse response = server.handle(body, null, null, null, null);

        assertThat(response.status()).isEqualTo(200);
        Map<?, ?> result = result(response);
        assertThat(result.get("protocolVersion")).isEqualTo("2025-06-18");
        assertThat(result.containsKey("resultType")).isFalse();
        assertThat(((Map<?, ?>) result.get("serverInfo")).get("name")).isEqualTo("TestServer");
        assertThat(((Map<?, ?>) result.get("capabilities")).containsKey("tools")).isTrue();
    }

    @Test
    void initializeWithAnUnknownVersionAnswersWithTheNewestLegacyOne() {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"1999-01-01\"}}";

        assertThat(result(server.handle(body, null, null, null, null)).get("protocolVersion")).isEqualTo("2025-11-25");
    }

    @Test
    void legacyRequestsWorkWithOrWithoutTheVersionHeader() {
        String list = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
        String call = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"echo\",\"arguments\":{\"text\":\"old\"}}}";

        McpResponse withHeader = server.handle(list, "2025-11-25", null, null, USER);
        McpResponse withoutHeader = server.handle(list, null, null, null, USER);
        McpResponse called = server.handle(call, "2025-11-25", null, null, USER);

        assertThat(((List<?>) result(withHeader).get("tools"))).hasSize(1);
        assertThat(((List<?>) result(withoutHeader).get("tools"))).hasSize(1);
        assertThat(result(called).containsKey("resultType")).isFalse();
        assertThat(result(called).get("isError")).isEqualTo(false);
    }

    @Test
    void aLegacyRequestWithAnUnsupportedVersionHeaderIs400() {
        String list = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";

        assertThat(server.handle(list, "1999-01-01", null, null, USER).status()).isEqualTo(400);
        McpResponse modernHeaderOnly = server.handle(list, "2026-07-28", null, null, USER);
        assertThat(modernHeaderOnly.status()).isEqualTo(400);
        assertThat(String.valueOf(error(modernHeaderOnly).get("message"))).contains("_meta");
    }

    // ---- shape of the message ---------------------------------------------------------------

    @Test
    void notificationsAreAcceptedWith202AndNoBody() {
        McpResponse response = server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                null, null, null, null);

        assertThat(response.status()).isEqualTo(202);
        assertThat(response.body()).isNull();
    }

    @Test
    void badMessagesAre400WithTheRightJsonRpcCode() {
        assertThat(error(server.handle("{not json", null, null, null, null)).get("code")).isEqualTo(-32700.0);
        assertThat(error(server.handle("[]", null, null, null, null)).get("code")).isEqualTo(-32600.0);
        assertThat(error(server.handle("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"ping\"}", null, null, null, null))
                .get("code")).isEqualTo(-32600.0);
        // A JSON-RPC response (a client never sends one on this transport).
        assertThat(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}", null, null, null, null).status())
                .isEqualTo(400);
        assertThat(server.handle("{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"ping\"}", null, null, null, null).status())
                .isEqualTo(400);
        assertThat(server.handle(null, null, null, null, null).status()).isEqualTo(400);
    }

    @Test
    void pingWorksInBothEras() {
        assertThat(result(modern("ping", null, null)).get("resultType")).isEqualTo("complete");
        assertThat(result(server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", null, null, null, null)))
                .isEmpty();
    }
}
