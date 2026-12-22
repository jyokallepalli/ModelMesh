package com.jyoka.modelmesh.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.jyoka.modelmesh.budget.BudgetExceededException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class BudgetErrorTest {

    private final BudgetExceededException error = new BudgetExceededException("acme", 5.0, 5.2, 3600);

    @Test
    void theAnswerIs429WithRetryAfterUntilTheWindowEnds() {
        ResponseEntity<Map<String, Object>> response = new ApiExceptionHandler().budgetExceeded(error);

        assertThat(response.getStatusCode().value()).isEqualTo(429);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("3600");
        assertThat(response.getBody().get("error")).isEqualTo("budget_exceeded");
        assertThat(response.getBody().get("limitUsd")).isEqualTo(5.0);
        assertThat(response.getBody().get("spentUsd")).isEqualTo(5.2);
    }

    @Test
    void jobsAndTheMcpToolDescribeItTheSameWay() {
        ApiExceptionHandler.Rendered rendered = ApiExceptionHandler.describe(error);

        assertThat(rendered.status()).isEqualTo(429);
        assertThat(rendered.code()).isEqualTo("budget_exceeded");
        assertThat(rendered.retryAfterSeconds()).isEqualTo(3600);
    }
}
