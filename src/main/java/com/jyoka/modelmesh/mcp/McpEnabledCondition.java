package com.jyoka.modelmesh.mcp;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** True unless mesh.mcp.enabled=false: the MCP endpoint is on by default. */
public class McpEnabledCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return Boolean.parseBoolean(context.getEnvironment().getProperty("mesh.mcp.enabled", "true"));
    }
}
