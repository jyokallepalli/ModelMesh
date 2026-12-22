package com.jyoka.modelmesh.provider;

import com.jyoka.modelmesh.api.ChatRequest;
import java.util.function.Consumer;

public interface Provider {
    String name();

    /** The simplest call: the prompt in, the answer text out. */
    String chat(ChatRequest request);

    /** Relative price of one request, used by cost-based routing. */
    default double costPerRequest() {
        return 1.0;
    }

    /** Capabilities, limits, prices and operator rules used for routing. */
    default ProviderProfile profile() {
        return ProviderProfile.DEFAULT;
    }

    /** The model behind this provider, shown in responses. */
    default String model() {
        return name();
    }

    /**
     * The answer in the common shape: text, model, tokens used and finish reason. A provider
     * that reports real token counts overrides this. For any other provider the gateway
     * estimates the tokens (see {@link Usage#estimateTokens}) and marks them as estimated.
     */
    default Completion complete(ChatRequest request) {
        String text = chat(request);
        return new Completion(text, model(),
                new Usage(Usage.estimateTokens(request.prompt()), Usage.estimateTokens(text), true),
                FinishReason.STOP);
    }

    /**
     * Streams the answer: onDelta is called with each piece of text as it arrives, then the
     * finished Completion is returned. A provider that can really stream overrides this.
     * The default gets the whole answer first and then hands it over in word-sized pieces,
     * so every provider can be used through the streaming endpoint.
     */
    default Completion stream(ChatRequest request, Consumer<String> onDelta) {
        Completion completion = complete(request);
        for (String chunk : Completion.chunks(completion.text())) {
            onDelta.accept(chunk);
        }
        return completion;
    }
}
