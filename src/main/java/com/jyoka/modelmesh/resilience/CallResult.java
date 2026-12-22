package com.jyoka.modelmesh.resilience;

import com.jyoka.modelmesh.provider.Completion;

/** A successful call: the text, how many attempts it took, and the full answer (may be null in old callers). */
public record CallResult(String text, int attempts, Completion completion) {
    public CallResult(String text, int attempts) {
        this(text, attempts, null);
    }
}
