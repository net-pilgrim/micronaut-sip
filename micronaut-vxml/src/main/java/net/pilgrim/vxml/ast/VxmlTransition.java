package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 3.0 Data-Flow-Presentation (DFP) Flow Layer {@code <transition event="..." cond="..." target="...">}
 * inside a {@link VxmlState}.
 */
public final class VxmlTransition implements VxmlNode {

    private final String event;
    private final String cond;
    private final String target;
    private final List<VxmlExecutable> executables;

    public VxmlTransition(String event, String cond, String target, List<VxmlExecutable> executables) {
        this.event = event != null ? event.trim() : null;
        this.cond = cond != null ? cond.trim() : null;
        this.target = target != null ? target.trim() : null;
        this.executables = executables != null ? new ArrayList<>(executables) : new ArrayList<>();
    }

    public String getEvent() {
        return event;
    }

    public String getCond() {
        return cond;
    }

    public String getTarget() {
        return target;
    }

    public List<VxmlExecutable> getExecutables() {
        return Collections.unmodifiableList(executables);
    }

    public boolean matchesEvent(String incomingEvent) {
        if (event == null || event.isBlank()) {
            return incomingEvent == null;
        }
        if (incomingEvent == null) {
            return false;
        }
        if ("*".equals(event) || ".".equals(event) || event.equals(incomingEvent)) {
            return true;
        }
        String prefix = event.endsWith(".*") ? event.substring(0, event.length() - 2) : event;
        return incomingEvent.equals(prefix) || incomingEvent.startsWith(prefix + ".");
    }

    @Override
    public String toString() {
        return "VxmlTransition{event='" + event + "', cond='" + cond + "', target='" + target + "'}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlTransition that)) return false;
        return Objects.equals(event, that.event)
                && Objects.equals(cond, that.cond)
                && Objects.equals(target, that.target)
                && Objects.equals(executables, that.executables);
    }

    @Override
    public int hashCode() {
        return Objects.hash(event, cond, target, executables);
    }
}
