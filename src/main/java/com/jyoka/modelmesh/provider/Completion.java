package com.jyoka.modelmesh.provider;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * One finished answer from a provider, in a shape that does not depend on which
 * provider gave it: the text, the model that wrote it, the tokens used and why it ended.
 */
public record Completion(String text, String model, Usage usage, String finishReason) {

    private static final Pattern AFTER_WHITESPACE = Pattern.compile("(?<=\\s)(?=\\S)");

    /**
     * Splits text into word-sized pieces for streaming. Whitespace stays attached to the
     * piece before it, so joining the pieces gives back exactly the original text.
     */
    public static List<String> chunks(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        for (String piece : AFTER_WHITESPACE.split(text)) {
            if (!piece.isEmpty()) {
                out.add(piece);
            }
        }
        return out;
    }
}
