package com.jyoka.modelmesh.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.security.AuthPolicy.Decision;
import com.jyoka.modelmesh.security.AuthPolicy.Verdict;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthPolicyTest {

    private static final String USER_KEY = "user-key-123";
    private static final String ADMIN_KEY = "admin-key-456";

    private final AuthPolicy policy = new AuthPolicy(
            ApiKeyStore.parse("acme:user:" + ApiKeyStore.hash(USER_KEY)
                    + ",ops:admin:" + ApiKeyStore.hash(ADMIN_KEY)),
            Set.of("/metrics"));

    private static String bearer(String key) {
        return "Bearer " + key;
    }

    @Test
    void publicPathNeedsNoKey() {
        Decision d = policy.decide("/metrics", null, null);

        assertThat(d.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(d.caller()).isNull();
    }

    @Test
    void chatNeedsAKey() {
        assertThat(policy.decide("/v1/chat", null, null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
        assertThat(policy.decide("/v1/chat", bearer("wrong"), null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
    }

    @Test
    void aUserKeyReachesChatAndCarriesItsTenant() {
        Decision d = policy.decide("/v1/chat", bearer(USER_KEY), null);

        assertThat(d.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(d.caller()).isEqualTo(new Caller("acme", Role.USER));
    }

    @Test
    void theKeyCanComeInTheXApiKeyHeaderToo() {
        Decision d = policy.decide("/v1/chat", null, USER_KEY);

        assertThat(d.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(d.caller().tenant()).isEqualTo("acme");
    }

    @Test
    void bearerSchemeIsCaseInsensitiveAndTrimmed() {
        assertThat(policy.decide("/v1/chat", "bearer   " + USER_KEY + "  ", null).verdict())
                .isEqualTo(Verdict.ALLOW);
        assertThat(policy.decide("/v1/chat", "BEARER " + USER_KEY, null).verdict())
                .isEqualTo(Verdict.ALLOW);
    }

    @Test
    void aNonBearerAuthorizationHeaderIsIgnoredNotTrusted() {
        assertThat(policy.decide("/v1/chat", "Basic " + USER_KEY, null).verdict())
                .isEqualTo(Verdict.UNAUTHORIZED);
        assertThat(policy.decide("/v1/chat", "Basic abc", USER_KEY).verdict())
                .isEqualTo(Verdict.ALLOW);
    }

    @Test
    void adminPathsNeedAnAdminKey() {
        assertThat(policy.decide("/admin/providers/mock-a/failure-rate", bearer(USER_KEY), null).verdict())
                .isEqualTo(Verdict.FORBIDDEN);
        assertThat(policy.decide("/admin/metrics", bearer(USER_KEY), null).verdict())
                .isEqualTo(Verdict.FORBIDDEN);
        assertThat(policy.decide("/admin", bearer(USER_KEY), null).verdict())
                .isEqualTo(Verdict.FORBIDDEN);
        assertThat(policy.decide("/admin/metrics", null, null).verdict())
                .isEqualTo(Verdict.UNAUTHORIZED);

        Decision admin = policy.decide("/admin/metrics", bearer(ADMIN_KEY), null);
        assertThat(admin.verdict()).isEqualTo(Verdict.ALLOW);
        assertThat(admin.caller()).isEqualTo(new Caller("ops", Role.ADMIN));
    }

    @Test
    void anAdminKeyMayAlsoCallChat() {
        assertThat(policy.decide("/v1/chat", bearer(ADMIN_KEY), null).verdict()).isEqualTo(Verdict.ALLOW);
    }

    @Test
    void adminPathMatchingIgnoresCase() {
        assertThat(policy.decide("/ADMIN/metrics", bearer(USER_KEY), null).verdict())
                .isEqualTo(Verdict.FORBIDDEN);
        assertThat(policy.decide("/Admin/metrics", bearer(USER_KEY), null).verdict())
                .isEqualTo(Verdict.FORBIDDEN);
    }

    @Test
    void unknownPathsAlsoNeedAKeySoNothingLeaks() {
        assertThat(policy.decide("/does/not/exist", null, null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
        assertThat(policy.decide("/actuator/env", null, null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
        assertThat(policy.decide("/metrics/", null, null).verdict()).isEqualTo(Verdict.UNAUTHORIZED);
    }

    @Test
    void pathsBuiltToWalkAroundTheCheckAreRefused() {
        String[] tricks = {
                "/admin;x=1/providers/mock-a/failure-rate",
                "/admin/%2e%2e/v1/chat",
                "/%61dmin/metrics",
                "//admin/metrics",
                "/admin//metrics",
                "/v1/../admin/metrics",
                "/admin/./metrics",
                "/admin/..",
                "/admin\\metrics",
                "/admin/metrics\n",
                "admin/metrics",
                "",
        };
        for (String trick : tricks) {
            assertThat(policy.decide(trick, bearer(ADMIN_KEY), null).verdict())
                    .as("path %s", trick.replace("\n", "\\n"))
                    .isEqualTo(Verdict.BAD_REQUEST);
        }
        assertThat(policy.decide(null, bearer(ADMIN_KEY), null).verdict()).isEqualTo(Verdict.BAD_REQUEST);
    }

    @Test
    void aSuspiciousPathIsRefusedEvenWhenItLooksPublic() {
        assertThat(policy.decide("/metrics;x", null, null).verdict()).isEqualTo(Verdict.BAD_REQUEST);
    }

    @Test
    void knowsWhetherTheKeyWasMissing() {
        assertThat(AuthPolicy.keyMissing(null, null)).isTrue();
        assertThat(AuthPolicy.keyMissing("Bearer ", "  ")).isTrue();
        assertThat(AuthPolicy.keyMissing("Bearer abc", null)).isFalse();
        assertThat(AuthPolicy.keyMissing(null, "abc")).isFalse();
    }
}
