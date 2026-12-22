package com.jyoka.modelmesh.gateway;

import com.jyoka.modelmesh.provider.Completion;

/**
 * @param failovers how many providers were passed over (failed or circuit open)
 *                  before this one answered; 0 means the preferred provider answered
 * @param completion the provider's answer in the common shape (model, tokens, finish reason);
 *                  null for answers that came back from a shared cache, which stores only the text
 */
public record GatewayResult(String text, String provider, int attempts, int failovers, Completion completion) {
    public GatewayResult(String text, String provider, int attempts, int failovers) {
        this(text, provider, attempts, failovers, null);
    }
}
