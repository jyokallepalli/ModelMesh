package com.jyoka.modelmesh.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.security.ApiKeyStore;
import com.jyoka.modelmesh.security.AuthPolicy;
import com.jyoka.modelmesh.security.AuthPolicy.Decision;
import com.jyoka.modelmesh.security.AuthPolicy.Verdict;
import com.jyoka.modelmesh.security.Caller;
import com.jyoka.modelmesh.security.Role;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** /mcp sits behind the same API key rules as the rest of the gateway. */
class McpAuthTest {

    private final AuthPolicy policy = new AuthPolicy(
            ApiKeyStore.parse("acme:user:" + ApiKeyStore.hash("u-key") + ",ops:admin:" + ApiKeyStore.hash("a-key")),
            Set.of("/metrics"));

    @Test
    void theMcpEndpointNeedsAKey() {
        assertThat(policy.decide("/mcp", null, null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
        assertThat(policy.decide("/mcp", "Bearer wrong", null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
    }

    @Test
    void anyValidKeyReachesItAndCarriesItsTenantAndRole() {
        Decision user = policy.decide("/mcp", "Bearer u-key", null);
        Decision admin = policy.decide("/mcp", "Bearer a-key", null);

        assertThat(user.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(user.caller()).isEqualTo(new Caller("acme", Role.USER));
        assertThat(admin.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(admin.caller()).isEqualTo(new Caller("ops", Role.ADMIN));
    }
}
