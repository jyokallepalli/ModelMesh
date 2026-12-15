package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;

public interface Provider {
    String name();

    String chat(ChatRequest request);

    /** Relative price of one request, used by cost-based routing. */
    default double costPerRequest() {
        return 1.0;
    }
}
