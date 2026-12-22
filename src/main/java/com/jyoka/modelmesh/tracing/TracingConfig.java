package com.jyoka.modelmesh.tracing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * Request ids are always on. Recording and exporting spans is off until mesh.tracing.enabled=true.
 */
@Configuration
public class TracingConfig {

    @Bean(destroyMethod = "close")
    public Tracer tracer(@Value("${mesh.tracing.enabled:false}") boolean enabled,
                         @Value("${mesh.tracing.otlp-endpoint:http://localhost:4318}") String endpoint,
                         @Value("${mesh.tracing.service-name:modelmesh}") String serviceName,
                         @Value("${mesh.tracing.sample-rate:1.0}") double sampleRate,
                         @Value("${mesh.instance-id:}") String instanceId) {
        if (!enabled) {
            return Tracer.noop();
        }
        String instance = instanceId.isBlank() ? System.getenv("HOSTNAME") : instanceId;
        return Tracer.recording(new OtlpHttpExporter(endpoint, serviceName, instance), sampleRate);
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    public RequestIdFilter requestIdFilter(Tracer tracer) {
        return new RequestIdFilter(tracer);
    }
}
