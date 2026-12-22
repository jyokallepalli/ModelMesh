package com.jyoka.modelmesh.budget;

/** The tenant has spent its budget for the current window: 429 with Retry-After until the window ends. */
public class BudgetExceededException extends RuntimeException {
    private final String tenant;
    private final double limitUsd;
    private final double spentUsd;
    private final long retryAfterSeconds;

    public BudgetExceededException(String tenant, double limitUsd, double spentUsd, long retryAfterSeconds) {
        super(String.format(java.util.Locale.ROOT,
                "tenant %s has used its budget for this period ($%.6f of $%.6f); it resets in %d seconds",
                tenant, spentUsd, limitUsd, retryAfterSeconds));
        this.tenant = tenant;
        this.limitUsd = limitUsd;
        this.spentUsd = spentUsd;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public String tenant() {
        return tenant;
    }

    public double limitUsd() {
        return limitUsd;
    }

    public double spentUsd() {
        return spentUsd;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
