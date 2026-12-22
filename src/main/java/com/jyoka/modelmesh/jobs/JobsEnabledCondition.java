package com.jyoka.modelmesh.jobs;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** True only when mesh.jobs.enabled=true: the job API and its workers are off by default. */
public class JobsEnabledCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return Boolean.parseBoolean(context.getEnvironment().getProperty("mesh.jobs.enabled", "false"));
    }
}
