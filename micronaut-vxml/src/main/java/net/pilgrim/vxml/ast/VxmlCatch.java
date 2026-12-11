package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML {@code <catch event="..." count="..." cond="...">} event handler element.
 * Supports hierarchical W3C event prefix matching (e.g. {@code error} matches {@code error.badfetch}).
 */
public final class VxmlCatch implements VxmlExecutable {

    private final List<String> events;
    private final int count;
    private final String cond;
    private final List<VxmlExecutable> executables;

    public VxmlCatch(List<String> events, int count, String cond, List<VxmlExecutable> executables) {
        this.events = events != null ? new ArrayList<>(events) : new ArrayList<>();
        this.count = Math.max(1, count);
        this.cond = cond != null ? cond.trim() : null;
        this.executables = executables != null ? new ArrayList<>(executables) : new ArrayList<>();
    }

    public List<String> getEvents() {
        return Collections.unmodifiableList(events);
    }

    public int getCount() {
        return count;
    }

    public String getCond() {
        return cond;
    }

    public List<VxmlExecutable> getExecutables() {
        return Collections.unmodifiableList(executables);
    }

    /**
     * Checks whether this catch handler matches a thrown VoiceXML event name according to
     * W3C hierarchical prefix matching rules.
     */
    public boolean matchesEvent(String eventName) {
        if (eventName == null || eventName.isBlank()) {
            return false;
        }
        if (events.isEmpty()) {
            return true; // <catch> without event attribute catches all events
        }
        for (String pattern : events) {
            if (".".equals(pattern) || "*".equals(pattern) || pattern.equals(eventName)) {
                return true;
            }
            if (eventName.startsWith(pattern + ".")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return "VxmlCatch{events=" + events + ", count=" + count + ", cond='" + cond + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlCatch that)) return false;
        return count == that.count
                && Objects.equals(events, that.events)
                && Objects.equals(cond, that.cond)
                && Objects.equals(executables, that.executables);
    }

    @Override
    public int hashCode() {
        return Objects.hash(events, count, cond, executables);
    }
}
