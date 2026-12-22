package com.jyoka.modelmesh.experiment;

import com.jyoka.modelmesh.metrics.Metrics;
import com.jyoka.modelmesh.routing.Router;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Canary and shadow, both off unless a provider and a percent are set. A wrong provider name stops the start. */
@Configuration
public class ExperimentsConfig {

    @Bean
    public Experiments experiments(Router router, Metrics metrics,
            @Value("${mesh.canary.provider:}") String canaryProvider,
            @Value("${mesh.canary.percent:0}") double canaryPercent,
            @Value("${mesh.shadow.provider:}") String shadowProvider,
            @Value("${mesh.shadow.percent:0}") double shadowPercent,
            @Value("${mesh.shadow.threads:4}") int threads,
            @Value("${mesh.shadow.queue:64}") int queue) {
        Experiments e = new Experiments(router, metrics, threads, queue);
        e.setCanary(canaryProvider, canaryPercent);
        e.setShadow(shadowProvider, shadowPercent);
        return e;
    }
}
