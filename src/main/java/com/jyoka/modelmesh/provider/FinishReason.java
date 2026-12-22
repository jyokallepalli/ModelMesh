package com.jyoka.modelmesh.provider;

import java.util.Locale;

/** Why an answer ended, with the same three words for every provider. */
public final class FinishReason {
    public static final String STOP = "stop";
    public static final String LENGTH = "length";
    public static final String OTHER = "other";

    private FinishReason() {}

    /**
     * Maps a provider's own word. Claude's end_turn and stop_sequence mean the model
     * finished (stop), max_tokens means it was cut off (length), anything else is other.
     */
    public static String normalize(String providerReason) {
        if (providerReason == null) {
            return OTHER;
        }
        return switch (providerReason.toLowerCase(Locale.ROOT)) {
            case "end_turn", "stop_sequence", "stop" -> STOP;
            case "max_tokens", "length" -> LENGTH;
            default -> OTHER;
        };
    }
}
