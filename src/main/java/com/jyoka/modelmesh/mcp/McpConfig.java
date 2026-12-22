package com.jyoka.modelmesh.mcp;

import com.jyoka.modelmesh.api.MetricsController;
import com.jyoka.modelmesh.gateway.ChatService;
import com.jyoka.modelmesh.resilience.CircuitBreakers;
import com.jyoka.modelmesh.routing.Router;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/** MCP is on by default; set mesh.mcp.enabled=false to remove the /mcp endpoint. */
@Configuration
@Conditional(McpEnabledCondition.class)
public class McpConfig {

    @Bean
    public McpServer mcpServer(ChatService chat, Router router, CircuitBreakers breakers,
                               MetricsController metrics) {
        List<McpTool> tools = List.of(
                new ChatTool(chat),
                new ListProvidersTool(router, breakers),
                new GatewayStatsTool(metrics));
        return new McpServer(tools, "ModelMesh", "0.0.1",
                "ModelMesh is an LLM gateway. Use 'chat' to ask a model a question, 'list_providers' to see "
                        + "which providers are healthy, and 'gateway_stats' (admin keys only) for usage numbers.");
    }

}
