package net.pilgrim.statemachine.typed;

import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.runtime.StateMachineListener;
import net.pilgrim.statemachine.runtime.StateMachineSession;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * Strongly typed facade over {@link StateMachineSession}, inheriting its FIFO event queue,
 * thread-safe serialization, entry/exit microsteps, and virtual-thread timers.
 */
public final class TypedStateMachine<S extends Enum<S>, E extends Enum<E>, C> {

    public static final String CONTEXT_KEY = "ctx";

    private final TypedStateMachineDefinition<S, E, C> definition;
    private final StateMachineSession session;
    private final C context;

    TypedStateMachine(String sessionId, TypedStateMachineDefinition<S, E, C> definition, C context, boolean autoStart) {
        this.definition = Objects.requireNonNull(definition, "definition must not be null");
        this.context = context;
        this.session = new StateMachineSession(sessionId, definition.definition(), false);
        if (context != null) {
            this.session.setVariable(CONTEXT_KEY, context);
        }
        if (autoStart) {
            this.session.start();
        }
    }

    public void start() {
        session.start();
    }

    public String getSessionId() {
        return session.getSessionId();
    }

    public S getCurrentState() {
        return definition.resolveState(session.getCurrentState());
    }

    public C getContext() {
        return context;
    }

    public boolean isTerminated() {
        return session.isTerminated();
    }

    public void terminate() {
        session.terminate();
    }

    public boolean fire(E event) {
        Objects.requireNonNull(event, "event must not be null");
        return session.processEvent(new Event(event.name(), session.getSessionId(), Collections.emptyMap()));
    }

    public boolean fire(E event, Object payload) {
        Objects.requireNonNull(event, "event must not be null");
        Map<String, Object> data = payload != null
                ? Collections.singletonMap(TypedEvent.PAYLOAD_KEY, payload)
                : Collections.emptyMap();
        return session.processEvent(new Event(event.name(), session.getSessionId(), data));
    }

    public boolean fire(E event, Map<String, Object> data) {
        Objects.requireNonNull(event, "event must not be null");
        return session.processEvent(new Event(event.name(), session.getSessionId(), data));
    }

    public void raise(E event) {
        Objects.requireNonNull(event, "event must not be null");
        session.raise(event.name());
    }

    public void schedule(E event, Duration delay, String timerId) {
        Objects.requireNonNull(event, "event must not be null");
        Objects.requireNonNull(delay, "delay must not be null");
        session.send("'" + event.name() + "'", null, null, timerId != null ? "'" + timerId + "'" : null,
                delay.toMillis() + "ms", null, null);
    }

    public void cancelTimer(String timerId) {
        if (timerId != null) {
            session.cancelScheduledEvent("'" + timerId + "'");
        }
    }

    public void addListener(TypedStateMachineListener<S, E> listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        session.addListener(new StateMachineListener() {
            @Override
            public void onStateEntered(String stateId, boolean finalState) {
                listener.onStateEntered(definition.resolveState(stateId), finalState);
            }

            @Override
            public void onStateExited(String stateId) {
                listener.onStateExited(definition.resolveState(stateId));
            }

            @Override
            public void onStateChanged(String fromState, String toState, Event triggerEvent) {
                E ev = triggerEvent != null ? definition.resolveEvent(triggerEvent.getName()) : null;
                listener.onStateChanged(definition.resolveState(fromState), definition.resolveState(toState), ev);
            }

            @Override
            public void onTerminated() {
                listener.onTerminated();
            }
        });
    }

    public StateMachineSession session() {
        return session;
    }

    public TypedStateMachineDefinition<S, E, C> getDefinition() {
        return definition;
    }
}
