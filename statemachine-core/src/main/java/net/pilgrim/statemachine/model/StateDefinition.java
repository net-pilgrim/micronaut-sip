package net.pilgrim.statemachine.model;

import net.pilgrim.statemachine.action.Action;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * SCXML-aligned state definition holding entry/exit executable blocks and final-state metadata.
 */
public record StateDefinition(
        String id,
        boolean finalState,
        List<Action> onEntry,
        List<Action> onExit
) {
    public StateDefinition(String id, boolean finalState, List<Action> onEntry, List<Action> onExit) {
        this.id = Objects.requireNonNull(id, "state id must not be null").trim();
        this.finalState = finalState;
        this.onEntry = onEntry != null ? List.copyOf(onEntry) : Collections.emptyList();
        this.onExit = onExit != null ? List.copyOf(onExit) : Collections.emptyList();
    }
}
