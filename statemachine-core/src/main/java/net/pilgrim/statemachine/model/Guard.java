package net.pilgrim.statemachine.model;

import net.pilgrim.statemachine.runtime.StateMachineSession;

/**
 * Programmatic guard predicate evaluated before firing a {@link Transition}.
 */
@FunctionalInterface
public interface Guard {

    boolean evaluate(StateMachineSession session, Event event);
}
