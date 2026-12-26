package net.pilgrim.statemachine.typed;

import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.Guard;
import net.pilgrim.statemachine.model.StateDefinition;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.model.Transition;
import net.pilgrim.statemachine.runtime.StateMachineSession;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Fluent Java builder producing a reusable {@link TypedStateMachineDefinition}.
 */
public final class TypedStateMachineBuilder<S extends Enum<S>, E extends Enum<E>, C> {

    private final Class<S> stateType;
    private final Class<E> eventType;
    private final Map<String, E> eventsByName;

    private String id;
    private S initialState;
    private final Set<S> finalStates;
    private final Map<S, List<Action>> entryActions;
    private final Map<S, List<Action>> exitActions;
    private final List<TransitionBuilder> transitionBuilders = new ArrayList<>();

    public TypedStateMachineBuilder(Class<S> stateType, Class<E> eventType) {
        this.stateType = Objects.requireNonNull(stateType, "stateType must not be null");
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.id = stateType.getSimpleName();
        this.finalStates = EnumSet.noneOf(stateType);
        this.entryActions = new EnumMap<>(stateType);
        this.exitActions = new EnumMap<>(stateType);

        Map<String, E> eMap = new HashMap<>();
        for (E constant : eventType.getEnumConstants()) {
            eMap.put(constant.name(), constant);
        }
        this.eventsByName = Collections.unmodifiableMap(eMap);
    }

    public TypedStateMachineBuilder<S, E, C> id(String id) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        return this;
    }

    public TypedStateMachineBuilder<S, E, C> initial(S state) {
        this.initialState = Objects.requireNonNull(state, "initial state must not be null");
        return this;
    }

    @SafeVarargs
    public final TypedStateMachineBuilder<S, E, C> finalState(S... states) {
        for (S state : states) {
            finalStates.add(Objects.requireNonNull(state, "final state must not be null"));
        }
        return this;
    }

    public TypedStateMachineBuilder<S, E, C> onEntry(S state, Consumer<C> action) {
        Objects.requireNonNull(action, "action must not be null");
        return onEntry(state, (ctx, ev) -> action.accept(ctx));
    }

    public TypedStateMachineBuilder<S, E, C> onEntry(S state, BiConsumer<C, TypedEvent<E>> action) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(action, "action must not be null");
        return onEntryAction(state, wrapAction(action));
    }

    public TypedStateMachineBuilder<S, E, C> onEntryAction(S state, Action action) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(action, "action must not be null");
        entryActions.computeIfAbsent(state, k -> new ArrayList<>()).add(action);
        return this;
    }

    public TypedStateMachineBuilder<S, E, C> onExit(S state, Consumer<C> action) {
        Objects.requireNonNull(action, "action must not be null");
        return onExit(state, (ctx, ev) -> action.accept(ctx));
    }

    public TypedStateMachineBuilder<S, E, C> onExit(S state, BiConsumer<C, TypedEvent<E>> action) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(action, "action must not be null");
        return onExitAction(state, wrapAction(action));
    }

    public TypedStateMachineBuilder<S, E, C> onExitAction(S state, Action action) {
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(action, "action must not be null");
        exitActions.computeIfAbsent(state, k -> new ArrayList<>()).add(action);
        return this;
    }

    public TransitionBuilder transition() {
        TransitionBuilder tb = new TransitionBuilder();
        transitionBuilders.add(tb);
        return tb;
    }

    public TypedStateMachineDefinition<S, E, C> build() {
        S[] constants = stateType.getEnumConstants();
        if (constants.length == 0) {
            throw new IllegalStateException("State enum " + stateType.getName() + " has no constants");
        }
        S effectiveInitial = initialState != null ? initialState : constants[0];

        Map<String, StateDefinition> states = new LinkedHashMap<>();
        for (S constant : constants) {
            states.put(constant.name(), new StateDefinition(
                    constant.name(),
                    finalStates.contains(constant),
                    entryActions.getOrDefault(constant, Collections.emptyList()),
                    exitActions.getOrDefault(constant, Collections.emptyList())
            ));
        }

        List<Transition> transitions = new ArrayList<>(transitionBuilders.size());
        for (TransitionBuilder tb : transitionBuilders) {
            transitions.add(tb.toTransition());
        }

        StateMachineDefinition rawDef = new StateMachineDefinition(
                id,
                effectiveInitial.name(),
                "current_state",
                Collections.emptyList(),
                Collections.emptyList(),
                transitions,
                states
        );
        return new TypedStateMachineDefinition<>(stateType, eventType, rawDef);
    }

    @SuppressWarnings("unchecked")
    private C extractContext(StateMachineSession session) {
        return session != null ? (C) session.getVariable(TypedStateMachine.CONTEXT_KEY) : null;
    }

    private TypedEvent<E> toTypedEvent(Event ev) {
        E type = ev != null ? eventsByName.get(ev.getName()) : null;
        return new TypedEvent<>(type, ev);
    }

    private Action wrapAction(BiConsumer<C, TypedEvent<E>> action) {
        return (session, ev) -> action.accept(extractContext(session), toTypedEvent(ev));
    }

    public final class TransitionBuilder {

        private final List<S> fromStates = new ArrayList<>();
        private final List<E> onEvents = new ArrayList<>();
        private boolean anyEvent = false;
        private S targetState;
        private String condExpr;
        private Guard guard;
        private final List<Action> actions = new ArrayList<>();

        @SafeVarargs
        public final TransitionBuilder from(S... states) {
            for (S s : states) {
                fromStates.add(Objects.requireNonNull(s, "source state must not be null"));
            }
            return this;
        }

        @SafeVarargs
        public final TransitionBuilder on(E... events) {
            for (E e : events) {
                onEvents.add(Objects.requireNonNull(e, "event must not be null"));
            }
            return this;
        }

        public TransitionBuilder onAny() {
            this.anyEvent = true;
            return this;
        }

        public TransitionBuilder to(S target) {
            this.targetState = Objects.requireNonNull(target, "target state must not be null");
            return this;
        }

        public TransitionBuilder when(Predicate<C> predicate) {
            Objects.requireNonNull(predicate, "guard predicate must not be null");
            return when((ctx, ev) -> predicate.test(ctx));
        }

        public TransitionBuilder when(BiPredicate<C, TypedEvent<E>> predicate) {
            Objects.requireNonNull(predicate, "guard predicate must not be null");
            return whenGuard((session, ev) -> predicate.test(extractContext(session), toTypedEvent(ev)));
        }

        public TransitionBuilder whenGuard(Guard rawGuard) {
            Objects.requireNonNull(rawGuard, "guard must not be null");
            Guard existing = this.guard;
            this.guard = existing == null
                    ? rawGuard
                    : (session, ev) -> existing.evaluate(session, ev) && rawGuard.evaluate(session, ev);
            return this;
        }

        public TransitionBuilder whenExpr(String scxmlCond) {
            this.condExpr = scxmlCond;
            return this;
        }

        public TransitionBuilder perform(Consumer<C> action) {
            Objects.requireNonNull(action, "action must not be null");
            return perform((ctx, ev) -> action.accept(ctx));
        }

        public TransitionBuilder perform(BiConsumer<C, TypedEvent<E>> action) {
            Objects.requireNonNull(action, "action must not be null");
            actions.add(wrapAction(action));
            return this;
        }

        public TransitionBuilder performAction(Action rawAction) {
            Objects.requireNonNull(rawAction, "action must not be null");
            actions.add(rawAction);
            return this;
        }

        private Transition toTransition() {
            String stateSpec = fromStates.isEmpty()
                    ? null
                    : String.join(" ", fromStates.stream().map(Enum::name).toList());
            String eventSpec = anyEvent
                    ? "*"
                    : (onEvents.isEmpty() ? null : String.join(" ", onEvents.stream().map(Enum::name).toList()));
            String targetSpec = targetState != null ? targetState.name() : null;
            return new Transition(eventSpec, stateSpec, targetSpec, condExpr, guard, actions);
        }
    }
}
