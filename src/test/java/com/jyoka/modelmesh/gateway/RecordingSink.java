package com.jyoka.modelmesh.gateway;

import java.util.ArrayList;
import java.util.List;

/** A stream sink for tests: remembers what it was given, in order. */
public class RecordingSink implements StreamSink {
    public final List<String> starts = new ArrayList<>();
    public final List<String> deltas = new ArrayList<>();

    @Override
    public synchronized void start(String provider, String model) {
        starts.add(provider + "/" + model);
    }

    @Override
    public synchronized void delta(String text) {
        deltas.add(text);
    }

    public synchronized String text() {
        return String.join("", deltas);
    }

    public synchronized int deltaCount() {
        return deltas.size();
    }

    public synchronized boolean started() {
        return !starts.isEmpty();
    }
}
