package net.pilgrim.statemachine.action;

import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.runtime.StateMachineSession;

/**
 * SCXML {@code <raise event="..."/>} action enqueuing an internal event on the active session.
 */
public record RaiseAction(String event) implements Action {

    @Override
    public void execute(StateMachineSession session, Event currentEvent) {
        if (event != null && !event.isBlank()) {
            session.raise(event);
        }
    }
}
