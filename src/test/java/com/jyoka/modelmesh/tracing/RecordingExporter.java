package com.jyoka.modelmesh.tracing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Keeps finished spans in memory so a test can look at them. */
public class RecordingExporter implements SpanExporter {
    private final List<Span> spans = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void export(Span span) {
        spans.add(span);
    }

    public List<Span> spans() {
        synchronized (spans) {
            return new ArrayList<>(spans);
        }
    }

    public Span only(String namePrefix) {
        List<Span> found = spans().stream().filter(s -> s.name().startsWith(namePrefix)).toList();
        if (found.size() != 1) {
            throw new AssertionError("expected exactly one span starting with '" + namePrefix + "' but found "
                    + found.size() + " in " + spans().stream().map(Span::name).toList());
        }
        return found.get(0);
    }

    public List<Span> all(String namePrefix) {
        return spans().stream().filter(s -> s.name().startsWith(namePrefix)).toList();
    }
}
