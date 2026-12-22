package com.jyoka.modelmesh.gateway;

/** Where a streamed answer goes. start() is called once, just before the first piece of text. */
public interface StreamSink {
    void start(String provider, String model);

    void delta(String text);
}
