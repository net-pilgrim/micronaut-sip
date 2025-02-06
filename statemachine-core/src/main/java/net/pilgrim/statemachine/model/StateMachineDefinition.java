package net.pilgrim.statemachine.model;

import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.action.VarAction;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable definition of an event-driven SCXML / state machine.
 */
public record StateMachineDefinition(
        String id,
        String initialState,
        String stateVariable,
        List<VarAction> variables,
        List<Action> initActions,
        List<Transition> transitions,
        Map<String, StateDefinition> states
) {

    public StateMachineDefinition(
            String id,
            String initialState,
            String stateVariable,
            List<VarAction> variables,
            List<Action> initActions,
            List<Transition> transitions
    ) {
        this(id, initialState, stateVariable, variables, initActions, transitions, Collections.emptyMap());
    }

    public StateMachineDefinition(
            String id,
            String initialState,
            String stateVariable,
            List<VarAction> variables,
            List<Action> initActions,
            List<Transition> transitions,
            Map<String, StateDefinition> states
    ) {
        this.id = id != null ? id : "statemachine";
        this.initialState = initialState != null ? initialState : "init";
        this.stateVariable = stateVariable != null && !stateVariable.isBlank() ? stateVariable : "current_state";
        this.variables = variables != null ? List.copyOf(variables) : Collections.emptyList();
        this.initActions = initActions != null ? List.copyOf(initActions) : Collections.emptyList();
        this.transitions = transitions != null ? List.copyOf(transitions) : Collections.emptyList();
        this.states = states != null ? Collections.unmodifiableMap(new LinkedHashMap<>(states)) : Collections.emptyMap();
    }

    public StateDefinition getState(String stateId) {
        return stateId != null ? states.get(stateId) : null;
    }
}
