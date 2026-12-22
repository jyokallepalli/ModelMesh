package com.jyoka.modelmesh.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.api.MetricsController;
import com.jyoka.modelmesh.cache.ResponseCache;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.gateway.Gateway;
import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.provider.MockProvider;
import com.jyoka.modelmesh.ratelimit.RateLimiter;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.resilience.ResilientCaller;
import com.jyoka.modelmesh.routing.Router;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import com.jyoka.modelmesh.util.MiniJson;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The three real tools, driven through the MCP server like a client would, on mock providers. */
class McpToolsTest {

    private static final Caller USER = new Caller("acme", Role.USER);
    private static final Caller ADMIN = new Caller("ops", Role.ADMIN);

    private final Metrics metrics = new Metrics();
    private final ResilientCaller caller = new ResilientCaller(1000, 3, 1, 10);
    private McpServer server;

    private McpServer server(RateLimiter limiter) {
        MockProvider a = new MockProvider("mock-a", 0, 0.0, 1.0);
        MockProvider b = new MockProvider("mock-b", 0, 0.0, 0.5);
        Router router = new Router(List.of(a, b), "round-robin");
        CircuitBreakers breakers = new CircuitBreakers(5, 60_000);
        ResponseCache cache = new ResponseCache(100, 60_000);
        ChatService chat = new ChatService(limiter, cache, new Gateway(router, caller, breakers, metrics), metrics);
        MetricsController stats = new MetricsController(metrics, breakers, cache, router);
        server = new McpServer(List.of(new ChatTool(chat), new ListProvidersTool(router, breakers),
                new GatewayStatsTool(stats)), "ModelMesh", "test", "x");
        return server;
    }

    @AfterEach
    void close() {
        caller.close();
    }

    private Map<?, ?> call(McpServer s, String tool, String arguments, Caller who) {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"},"
                + "\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}";
        McpResponse response = s.handle(body, "2026-07-28", "tools/call", tool, who);
        Map<?, ?> envelope = (Map<?, ?>) MiniJson.parse(response.body());
        return envelope.containsKey("error") ? envelope : (Map<?, ?>) envelope.get("result");
    }

    @Test
    void chatReturnsTheAnswerWithProviderModelAndUsage() {
        Map<?, ?> result = call(server(new RateLimiter(1000, 1000)), "chat", "{\"prompt\":\"hello mcp\"}", USER);

        assertThat(result.get("isError")).isEqualTo(false);
        Map<?, ?> out = (Map<?, ?>) result.get("structuredContent");
        assertThat(String.valueOf(out.get("text"))).endsWith("echo: hello mcp");
        assertThat(out.get("provider")).isIn("mock-a", "mock-b");
        assertThat(out.get("model")).isEqualTo("mock");
        assertThat(out.get("finishReason")).isEqualTo("stop");
        assertThat(out.get("cache")).isEqualTo("miss");
        Map<?, ?> usage = (Map<?, ?>) out.get("usage");
        assertThat(usage.get("estimated")).isEqualTo(true);
        assertThat(((Number) usage.get("outputTokens")).intValue()).isGreaterThan(0);
        Map<?, ?> content = (Map<?, ?>) ((List<?>) result.get("content")).get(0);
        assertThat(content.get("text")).isEqualTo(out.get("text"));
    }

    @Test
    void chatCountsAgainstTheCallersTenantAndHitsTheTenantsCache() {
        McpServer s = server(new RateLimiter(1000, 1000));

        call(s, "chat", "{\"prompt\":\"same\"}", USER);
        Map<?, ?> second = call(s, "chat", "{\"prompt\":\"same\"}", USER);
        Map<?, ?> otherTenant = call(s, "chat", "{\"prompt\":\"same\"}", ADMIN);

        assertThat(((Map<?, ?>) second.get("structuredContent")).get("cache")).isEqualTo("hit");
        assertThat(((Map<?, ?>) otherTenant.get("structuredContent")).get("cache")).isEqualTo("miss");
        assertThat(metrics.requestsByTenant()).containsEntry("acme", 2L).containsEntry("ops", 1L);
    }

    @Test
    void bypassCacheAsksAProviderAgain() {
        McpServer s = server(new RateLimiter(1000, 1000));

        call(s, "chat", "{\"prompt\":\"fresh\"}", USER);
        Map<?, ?> again = call(s, "chat", "{\"prompt\":\"fresh\",\"bypass_cache\":true}", USER);

        assertThat(((Map<?, ?>) again.get("structuredContent")).get("cache")).isEqualTo("bypass");
    }

    @Test
    void badArgumentsAreToolErrorsTheModelCanReadAndFix() {
        McpServer s = server(new RateLimiter(1000, 1000));

        for (String arguments : new String[] {"{}", "{\"prompt\":\"  \"}", "{\"prompt\":5}",
                "{\"prompt\":\"x\",\"route_by\":\"fastest\"}", "{\"prompt\":\"x\",\"bypass_cache\":\"yes\"}"}) {
            Map<?, ?> result = call(s, "chat", arguments, USER);
            assertThat(result.get("isError")).isEqualTo(true);
            Map<?, ?> content = (Map<?, ?>) ((List<?>) result.get("content")).get(0);
            assertThat(String.valueOf(content.get("text"))).contains("argument");
        }
        assertThat(metrics.totalRequests()).isZero();
    }

    @Test
    void aRateLimitedCallIsAToolErrorThatSaysHowLongToWait() {
        McpServer s = server(new RateLimiter(1, 0.001));

        Map<?, ?> first = call(s, "chat", "{\"prompt\":\"one\"}", USER);
        Map<?, ?> second = call(s, "chat", "{\"prompt\":\"two\"}", USER);

        assertThat(first.get("isError")).isEqualTo(false);
        assertThat(second.get("isError")).isEqualTo(true);
        String text = String.valueOf(((Map<?, ?>) ((List<?>) second.get("content")).get(0)).get("text"));
        assertThat(text).startsWith("rate_limited").contains("Try again in");
    }

    @Test
    void chatRoutesByCostWhenAsked() {
        McpServer s = server(new RateLimiter(1000, 1000));

        Map<?, ?> result = call(s, "chat", "{\"prompt\":\"cheap please\",\"route_by\":\"cost\"}", USER);

        assertThat(((Map<?, ?>) result.get("structuredContent")).get("provider")).isEqualTo("mock-b");
    }

    @Test
    void listProvidersShowsBothProvidersAndTheirCircuits() {
        Map<?, ?> result = call(server(new RateLimiter(1000, 1000)), "list_providers", "{}", USER);

        List<?> providers = (List<?>) ((Map<?, ?>) result.get("structuredContent")).get("providers");
        assertThat(providers).hasSize(2);
        Map<?, ?> first = (Map<?, ?>) providers.get(0);
        assertThat(first.get("name")).isEqualTo("mock-a");
        assertThat(first.get("model")).isEqualTo("mock");
        assertThat(first.get("circuit")).isEqualTo("CLOSED");
    }

    @Test
    void gatewayStatsIsForAdminsOnly() {
        McpServer s = server(new RateLimiter(1000, 1000));
        call(s, "chat", "{\"prompt\":\"count me\"}", USER);

        Map<?, ?> denied = call(s, "gateway_stats", "{}", USER);
        Map<?, ?> allowed = call(s, "gateway_stats", "{}", ADMIN);

        assertThat(denied.containsKey("error")).isTrue();
        assertThat(allowed.get("isError")).isEqualTo(false);
        Map<?, ?> stats = (Map<?, ?>) allowed.get("structuredContent");
        assertThat(((Map<?, ?>) stats.get("requests")).get("total")).isEqualTo(1.0);
        assertThat(((Map<?, ?>) stats.get("tenants")).get("acme")).isEqualTo(1.0);
    }

    @Test
    void everyToolDefinitionHasTheFieldsAClientNeeds() {
        McpServer s = server(new RateLimiter(1000, 1000));
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";

        List<?> tools = (List<?>) ((Map<?, ?>) ((Map<?, ?>) MiniJson.parse(
                s.handle(body, null, null, null, ADMIN).body())).get("result")).get("tools");

        assertThat(tools).hasSize(3);
        for (Object tool : tools) {
            Map<?, ?> t = (Map<?, ?>) tool;
            assertThat(String.valueOf(t.get("name"))).matches("[A-Za-z0-9_.-]{1,128}");
            assertThat(String.valueOf(t.get("description"))).isNotBlank();
            assertThat(((Map<?, ?>) t.get("inputSchema")).get("type")).isEqualTo("object");
        }
    }
}
