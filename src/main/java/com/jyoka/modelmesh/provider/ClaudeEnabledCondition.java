package com.jyoka.modelmesh.provider;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** True only when mesh.providers.claude.enabled=true, so Claude is strictly opt-in. */
public class ClaudeEnabledCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return Boolean.parseBoolean(context.getEnvironment().getProperty("mesh.providers.claude.enabled", "false"));
    }
}
