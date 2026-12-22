package com.jyoka.modelmesh.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RouteOptionsTest {

    @Test
    void noHeadersGivesPlainOptions() {
        RouteOptions o = RouteOptions.fromHeaders(null, null, null, null, null);

        assertThat(o.routeBy()).isNull();
        assertThat(o.requires()).isEmpty();
        assertThat(o.maxCostUsd()).isNull();
        assertThat(o.timeoutMs()).isNull();
        assertThat(o.tenant()).isNull();
    }

    @Test
    void parsesAllHeaders() {
        RouteOptions o = RouteOptions.fromHeaders("cost", "Reasoning, long-context", " 0.002 ", "1500", "acme");

        assertThat(o.routeBy()).isEqualTo("cost");
        assertThat(o.requires()).containsOnly("reasoning", "long-context");
        assertThat(o.maxCostUsd()).isEqualTo(0.002);
        assertThat(o.timeoutMs()).isEqualTo(1500L);
        assertThat(o.tenant()).isEqualTo("acme");
    }

    @Test
    void blankHeadersAreTreatedAsAbsent() {
        RouteOptions o = RouteOptions.fromHeaders("", " ", " ", "", null);

        assertThat(o.requires()).isEmpty();
        assertThat(o.maxCostUsd()).isNull();
        assertThat(o.timeoutMs()).isNull();
    }

    @Test
    void badBudgetsAndTimeoutsAreRejectedWithAMessageThatNamesTheHeader() {
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, "cheap", null, null))
                .isInstanceOf(InvalidRequestException.class).hasMessageContaining("X-Max-Cost-Usd");
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, "0", null, null))
                .isInstanceOf(InvalidRequestException.class).hasMessageContaining("X-Max-Cost-Usd");
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, "-1", null, null))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, "NaN", null, null))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, "Infinity", null, null))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, null, "soon", null))
                .isInstanceOf(InvalidRequestException.class).hasMessageContaining("X-Timeout-Ms");
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, null, "0", null))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, null, "-5", null))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> RouteOptions.fromHeaders(null, null, null, "1.5", null))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void withTenantKeepsEverythingElse() {
        RouteOptions o = RouteOptions.fromHeaders("latency", "chat", "1", "100", null).withTenant("ops");

        assertThat(o.tenant()).isEqualTo("ops");
        assertThat(o.routeBy()).isEqualTo("latency");
        assertThat(o.requires()).containsOnly("chat");
        assertThat(o.timeoutMs()).isEqualTo(100L);
    }
}
