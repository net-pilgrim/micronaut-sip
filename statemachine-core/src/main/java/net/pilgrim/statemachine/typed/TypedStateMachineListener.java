package net.pilgrim.statemachine.typed;

/**
 * Strongly typed lifecycle listener for a {@link TypedStateMachine}.
 */
public interface TypedStateMachineListener<S extends Enum<S>, E extends Enum<E>> {

    default void onStateEntered(S state, boolean finalState) {}

    default void onStateExited(S state) {}

    default void onStateChanged(S fromState, S toState, E triggerEvent) {}

    default void onTerminated() {}
}
