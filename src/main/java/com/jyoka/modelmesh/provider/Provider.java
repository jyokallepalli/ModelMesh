package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;

public interface Provider {
    String name();

    String chat(ChatRequest request);
}
