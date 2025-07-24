package net.pilgrim.vxml.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * VoiceXML 3.0 Data-Flow-Presentation (DFP) Flow Layer SCXML-aligned {@code <state id="...">} / {@code <final id="...">}.
 */
public final class VxmlState implements VxmlNode {

    private final String id;
    private final boolean finalState;
    private final List<VxmlExecutable> onEntry;
    private final List<VxmlExecutable> onExit;
    private final List<VxmlTransition> transitions;

    public VxmlState(String id,
                     boolean finalState,
                     List<VxmlExecutable> onEntry,
                     List<VxmlExecutable> onExit,
                     List<VxmlTransition> transitions) {
        this.id = Objects.requireNonNull(id, "state id cannot be null").trim();
        this.finalState = finalState;
        this.onEntry = onEntry != null ? new ArrayList<>(onEntry) : new ArrayList<>();
        this.onExit = onExit != null ? new ArrayList<>(onExit) : new ArrayList<>();
        this.transitions = transitions != null ? new ArrayList<>(transitions) : new ArrayList<>();
    }

    public String getId() {
        return id;
    }

    public boolean isFinalState() {
        return finalState;
    }

    public List<VxmlExecutable> getOnEntry() {
        return Collections.unmodifiableList(onEntry);
    }

    public List<VxmlExecutable> getOnExit() {
        return Collections.unmodifiableList(onExit);
    }

    public List<VxmlTransition> getTransitions() {
        return Collections.unmodifiableList(transitions);
    }

    @Override
    public String toString() {
        return "VxmlState{id='" + id + "', finalState=" + finalState + ", transitions=" + transitions.size() + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VxmlState that)) return false;
        return finalState == that.finalState
                && Objects.equals(id, that.id)
                && Objects.equals(onEntry, that.onEntry)
                && Objects.equals(onExit, that.onExit)
                && Objects.equals(transitions, that.transitions);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, finalState, onEntry, onExit, transitions);
    }
}
