package com.jyoka.modelmesh.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.security.ApiKeyStore;
import com.jyoka.modelmesh.security.AuthPolicy;
import java.io.InputStream;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The "cluster" profile file: what the Kubernetes manifests and the Compose cluster rely on. */
class ClusterProfileTest {

    private static Properties load() throws Exception {
        Properties props = new Properties();
        try (InputStream in = ClusterProfileTest.class.getResourceAsStream("/application-cluster.properties")) {
            assertThat(in).as("application-cluster.properties on the classpath").isNotNull();
            props.load(in);
        }
        return props;
    }

    @Test
    void probesAndGracefulShutdownAreOn() throws Exception {
        Properties p = load();

        assertThat(p.getProperty("management.endpoint.health.probes.enabled")).isEqualTo("true");
        assertThat(p.getProperty("server.shutdown")).isEqualTo("graceful");
        assertThat(p.getProperty("spring.lifecycle.timeout-per-shutdown-phase")).isEqualTo("20s");
        assertThat(p.getProperty("mesh.redis.enabled")).isEqualTo("true");
    }

    @Test
    void withAuthenticationOnTheProbesAndMetricsNeedNoKeyButEverythingElseDoes() throws Exception {
        Set<String> paths = new LinkedHashSet<>();
        for (String path : load().getProperty("mesh.auth.public-paths").split(",")) {
            paths.add(path.trim());
        }
        ApiKeyStore store = ApiKeyStore.parse("acme:user:" + ApiKeyStore.hash("k"));
        AuthPolicy policy = new AuthPolicy(store, paths);

        for (String open : new String[] {"/metrics", "/actuator/health", "/actuator/health/liveness",
                "/actuator/health/readiness"}) {
            assertThat(policy.decide(open, null, null).verdict()).as(open).isEqualTo(AuthPolicy.Verdict.ALLOW);
        }
        for (String closed : new String[] {"/v1/chat", "/admin/metrics", "/admin/providers", "/mcp"}) {
            assertThat(policy.decide(closed, null, null).verdict()).as(closed).isEqualTo(AuthPolicy.Verdict.UNAUTHORIZED);
        }
    }
}
