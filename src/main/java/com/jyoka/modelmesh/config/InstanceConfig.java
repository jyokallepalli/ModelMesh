package com.jyoka.modelmesh.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/** Registers the X-Served-By filter. Set mesh.instance-id to choose the name; it defaults to the host name. */
@Configuration
public class InstanceConfig {

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public InstanceIdFilter instanceIdFilter(@Value("${mesh.instance-id:}") String instanceId) {
        return new InstanceIdFilter(instanceId);
    }
}
