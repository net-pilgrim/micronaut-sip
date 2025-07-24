package net.pilgrim.vxml.runtime;

@FunctionalInterface
public interface VxmlTraceListener {
    VxmlTraceListener NOOP = event -> {};

    void onEvent(VxmlTraceEvent event);
}
