package net.pilgrim.statemachine.typed;

import net.pilgrim.statemachine.model.StateMachineDefinition;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable, reusable blueprint for a strongly typed state machine backed by {@link StateMachineDefinition}.
 */
public final class TypedStateMachineDefinition<S extends Enum<S>, E extends Enum<E>, C> {

    private final Class<S> stateType;
    private final Class<E> eventType;
    private final StateMachineDefinition definition;
    private final Map<String, S> statesByName;
    private final Map<String, E> eventsByName;

    public TypedStateMachineDefinition(Class<S> stateType, Class<E> eventType, StateMachineDefinition definition) {
        this.stateType = Objects.requireNonNull(stateType, "stateType must not be null");
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.definition = Objects.requireNonNull(definition, "definition must not be null");

        Map<String, S> sMap = new HashMap<>();
        for (S constant : stateType.getEnumConstants()) {
            sMap.put(constant.name(), constant);
        }
        this.statesByName = Collections.unmodifiableMap(sMap);

        Map<String, E> eMap = new HashMap<>();
        for (E constant : eventType.getEnumConstants()) {
            eMap.put(constant.name(), constant);
        }
        this.eventsByName = Collections.unmodifiableMap(eMap);
    }

    public static <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachineBuilder<S, E, C> builder(
            Class<S> stateType, Class<E> eventType) {
        return new TypedStateMachineBuilder<>(stateType, eventType);
    }

    public static <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachineBuilder<S, E, C> builder(
            String id, Class<S> stateType, Class<E> eventType) {
        return new TypedStateMachineBuilder<S, E, C>(stateType, eventType).id(id);
    }

    public TypedStateMachine<S, E, C> create(C context) {
        return create(UUID.randomUUID().toString(), context, true);
    }

    public TypedStateMachine<S, E, C> create(String sessionId, C context) {
        return create(sessionId, context, true);
    }

    public TypedStateMachine<S, E, C> create(String sessionId, C context, boolean autoStart) {
        return new TypedStateMachine<>(sessionId, this, context, autoStart);
    }

    public Class<S> stateType() {
        return stateType;
    }

    public Class<E> eventType() {
        return eventType;
    }

    public StateMachineDefinition definition() {
        return definition;
    }

    public S resolveState(String name) {
        return name != null ? statesByName.get(name) : null;
    }

    public E resolveEvent(String name) {
        return name != null ? eventsByName.get(name) : null;
    }
}
