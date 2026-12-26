package net.pilgrim.statemachine.annotation;

import io.micronaut.context.BeanContext;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.core.type.Argument;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.ExecutableMethod;
import jakarta.inject.Singleton;
import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.statemachine.typed.TypedEvent;
import net.pilgrim.statemachine.typed.TypedStateMachine;
import net.pilgrim.statemachine.typed.TypedStateMachineBuilder;
import net.pilgrim.statemachine.typed.TypedStateMachineDefinition;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Builds and caches {@link TypedStateMachineDefinition} blueprints from {@link StateMachine}-annotated
 * Micronaut beans using compile-time {@link ExecutableMethod} metadata (zero runtime reflection).
 */
@Singleton
public final class AnnotatedStateMachineFactory {

    private final BeanContext beanContext;
    private final Map<Class<?>, TypedStateMachineDefinition<?, ?, ?>> cache = new ConcurrentHashMap<>();

    public AnnotatedStateMachineFactory(BeanContext beanContext) {
        this.beanContext = Objects.requireNonNull(beanContext, "beanContext must not be null");
    }

    @SuppressWarnings("unchecked")
    public <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachineDefinition<S, E, C> getDefinition(Class<?> handlerClass) {
        Objects.requireNonNull(handlerClass, "handlerClass must not be null");
        return (TypedStateMachineDefinition<S, E, C>) cache.computeIfAbsent(handlerClass, this::resolveFromContext);
    }

    public <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachine<S, E, C> create(Class<?> handlerClass, C context) {
        TypedStateMachineDefinition<S, E, C> def = getDefinition(handlerClass);
        return def.create(context);
    }

    public <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachine<S, E, C> create(
            Class<?> handlerClass, String sessionId, C context) {
        TypedStateMachineDefinition<S, E, C> def = getDefinition(handlerClass);
        return def.create(sessionId, context);
    }

    public <S extends Enum<S>, E extends Enum<E>, C> TypedStateMachine<S, E, C> create(
            Class<?> handlerClass, String sessionId, C context, boolean autoStart) {
        TypedStateMachineDefinition<S, E, C> def = getDefinition(handlerClass);
        return def.create(sessionId, context, autoStart);
    }

    @SuppressWarnings("unchecked")
    private <T> TypedStateMachineDefinition<?, ?, ?> resolveFromContext(Class<T> handlerClass) {
        BeanDefinition<T> beanDef = beanContext.getBeanDefinition(handlerClass);
        T handler = beanContext.getBean(beanDef);
        return buildDefinition(beanDef, handler);
    }

    /**
     * Compiles a {@link TypedStateMachineDefinition} directly from a Micronaut {@link BeanDefinition}
     * and handler instance without consulting a {@link BeanContext}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <T, S extends Enum<S>, E extends Enum<E>, C> TypedStateMachineDefinition<S, E, C> buildDefinition(
            BeanDefinition<T> beanDef, T handler) {
        Objects.requireNonNull(beanDef, "beanDef must not be null");
        Objects.requireNonNull(handler, "handler must not be null");

        AnnotationValue<StateMachine> smAnn = beanDef.getAnnotation(StateMachine.class);
        if (smAnn == null) {
            throw new IllegalArgumentException(
                    "Bean " + beanDef.getBeanType().getName() + " is not annotated with @StateMachine");
        }

        Class<S> stateType = (Class<S>) smAnn.classValue("states")
                .filter(Class::isEnum)
                .orElseThrow(() -> new IllegalArgumentException(
                        "@StateMachine on " + beanDef.getBeanType().getName() + " must specify an enum 'states' type"));

        Class<E> eventType = (Class<E>) smAnn.classValue("events")
                .filter(Class::isEnum)
                .orElseThrow(() -> new IllegalArgumentException(
                        "@StateMachine on " + beanDef.getBeanType().getName() + " must specify an enum 'events' type"));

        String id = smAnn.stringValue("id").filter(s -> !s.isBlank())
                .orElse(beanDef.getBeanType().getSimpleName());

        Map<String, S> statesByName = indexEnum(stateType);
        Map<String, E> eventsByName = indexEnum(eventType);

        TypedStateMachineBuilder<S, E, C> builder = new TypedStateMachineBuilder<S, E, C>(stateType, eventType).id(id);

        smAnn.stringValue("initial").filter(s -> !s.isBlank()).ifPresent(initName ->
                builder.initial(requireEnum(statesByName, initName, "initial", beanDef.getBeanType().getSimpleName()))
        );

        for (String finalName : smAnn.stringValues("finals")) {
            if (!finalName.isBlank()) {
                builder.finalState(requireEnum(statesByName, finalName, "finals", beanDef.getBeanType().getSimpleName()));
            }
        }

        // Pass 1: collect @Guard methods so @OnTransition(guard = "...") can reference them in any order
        Map<String, BoundMethod<T, S, E>> guards = new HashMap<>();
        List<PendingTransition<T, S, E>> pendingTransitions = new ArrayList<>();

        for (ExecutableMethod<T, ?> method : beanDef.getExecutableMethods()) {
            if (method.hasAnnotation(Guard.class)) {
                Class<?> ret = method.getReturnType().getType();
                if (ret != boolean.class && ret != Boolean.class) {
                    throw new IllegalArgumentException(
                            "@Guard method " + methodDesc(beanDef, method) + " must return boolean or Boolean");
                }
                String guardName = method.stringValue(Guard.class)
                        .filter(s -> !s.isBlank())
                        .orElse(method.getMethodName());
                BoundMethod<T, S, E> bound = bind(method, handler, stateType, eventType, statesByName, eventsByName);
                if (guards.put(guardName, bound) != null) {
                    throw new IllegalArgumentException(
                            "Duplicate @Guard name '" + guardName + "' on " + beanDef.getBeanType().getName());
                }
            }

            if (method.hasAnnotation(OnEntry.class)) {
                String[] entryStates = method.stringValues(OnEntry.class);
                if (entryStates.length == 0) {
                    throw new IllegalArgumentException("@OnEntry on " + methodDesc(beanDef, method) + " must specify at least one state");
                }
                Action action = bind(method, handler, stateType, eventType, statesByName, eventsByName).asAction();
                for (String s : entryStates) {
                    builder.onEntryAction(requireEnum(statesByName, s, "@OnEntry", methodDesc(beanDef, method)), action);
                }
            }

            if (method.hasAnnotation(OnExit.class)) {
                String[] exitStates = method.stringValues(OnExit.class);
                if (exitStates.length == 0) {
                    throw new IllegalArgumentException("@OnExit on " + methodDesc(beanDef, method) + " must specify at least one state");
                }
                Action action = bind(method, handler, stateType, eventType, statesByName, eventsByName).asAction();
                for (String s : exitStates) {
                    builder.onExitAction(requireEnum(statesByName, s, "@OnExit", methodDesc(beanDef, method)), action);
                }
            }

            List<AnnotationValue<OnTransition>> transAnns = method.getAnnotationValuesByType(OnTransition.class);
            if (!transAnns.isEmpty()) {
                BoundMethod<T, S, E> bound = bind(method, handler, stateType, eventType, statesByName, eventsByName);
                for (AnnotationValue<OnTransition> ann : transAnns) {
                    int order = ann.intValue("order").orElse(0);
                    pendingTransitions.add(new PendingTransition<>(order, ann, method, bound));
                }
            }
        }

        // Stable sort by order (equal priorities preserve declaration order)
        pendingTransitions.sort(Comparator.comparingInt(PendingTransition::order));

        for (PendingTransition<T, S, E> pt : pendingTransitions) {
            AnnotationValue<OnTransition> ann = pt.annotation();
            String location = methodDesc(beanDef, pt.method());
            TypedStateMachineBuilder<S, E, C>.TransitionBuilder tb = builder.transition();

            for (String fromName : ann.stringValues("from")) {
                if (!fromName.isBlank()) {
                    tb.from(requireEnum(statesByName, fromName, "@OnTransition(from)", location));
                }
            }

            String[] onNames = ann.stringValues("on");
            boolean wildcard = false;
            for (String onName : onNames) {
                if ("*".equals(onName.trim())) {
                    wildcard = true;
                    break;
                }
            }
            if (wildcard) {
                tb.onAny();
            } else {
                for (String onName : onNames) {
                    if (!onName.isBlank()) {
                        tb.on(requireEnum(eventsByName, onName, "@OnTransition(on)", location));
                    }
                }
            }

            ann.stringValue("to").filter(s -> !s.isBlank()).ifPresent(toName ->
                    tb.to(requireEnum(statesByName, toName, "@OnTransition(to)", location))
            );

            ann.stringValue("cond").filter(s -> !s.isBlank()).ifPresent(tb::whenExpr);

            ann.stringValue("guard").filter(s -> !s.isBlank()).ifPresent(guardName -> {
                BoundMethod<T, S, E> guardMethod = guards.get(guardName);
                if (guardMethod == null) {
                    throw new IllegalArgumentException(
                            "Unknown @Guard '" + guardName + "' referenced by @OnTransition on " + location);
                }
                tb.whenGuard(guardMethod.asGuard());
            });

            tb.performAction(pt.bound().asAction());
        }

        return builder.build();
    }

    private static <E extends Enum<E>> Map<String, E> indexEnum(Class<E> enumClass) {
        Map<String, E> map = new HashMap<>();
        for (E constant : enumClass.getEnumConstants()) {
            map.put(constant.name(), constant);
        }
        return map;
    }

    private static <E extends Enum<E>> E requireEnum(Map<String, E> valid, String name, String attr, String location) {
        E resolved = valid.get(name.trim());
        if (resolved == null) {
            throw new IllegalArgumentException(
                    "Invalid enum constant '" + name + "' in " + attr + " on " + location + "; valid values: " + valid.keySet());
        }
        return resolved;
    }

    private static String methodDesc(BeanDefinition<?> beanDef, ExecutableMethod<?, ?> method) {
        return beanDef.getBeanType().getSimpleName() + "." + method.getMethodName() + "()";
    }

    private enum ArgKind {
        CONTEXT, TYPED_EVENT, EVENT_ENUM, STATE_ENUM, RAW_EVENT, SESSION
    }

    private record PendingTransition<T, S extends Enum<S>, E extends Enum<E>>(
            int order,
            AnnotationValue<OnTransition> annotation,
            ExecutableMethod<T, ?> method,
            BoundMethod<T, S, E> bound
    ) {}

    private static <T, S extends Enum<S>, E extends Enum<E>> BoundMethod<T, S, E> bind(
            ExecutableMethod<T, ?> method,
            T handler,
            Class<S> stateType,
            Class<E> eventType,
            Map<String, S> statesByName,
            Map<String, E> eventsByName) {
        Argument<?>[] args = method.getArguments();
        ArgKind[] kinds = new ArgKind[args.length];
        for (int i = 0; i < args.length; i++) {
            Class<?> t = args[i].getType();
            if (t == TypedEvent.class) {
                kinds[i] = ArgKind.TYPED_EVENT;
            } else if (t == Event.class) {
                kinds[i] = ArgKind.RAW_EVENT;
            } else if (t == StateMachineSession.class) {
                kinds[i] = ArgKind.SESSION;
            } else if (t == stateType) {
                kinds[i] = ArgKind.STATE_ENUM;
            } else if (t == eventType) {
                kinds[i] = ArgKind.EVENT_ENUM;
            } else {
                kinds[i] = ArgKind.CONTEXT;
            }
        }
        return new BoundMethod<>(method, handler, kinds, statesByName, eventsByName);
    }

    private record BoundMethod<T, S extends Enum<S>, E extends Enum<E>>(
            ExecutableMethod<T, ?> method,
            T handler,
            ArgKind[] argKinds,
            Map<String, S> statesByName,
            Map<String, E> eventsByName
    ) {
        private static final Object[] EMPTY_ARGS = new Object[0];

        Object invoke(StateMachineSession session, Event ev) {
            if (argKinds.length == 0) {
                return method.invoke(handler, EMPTY_ARGS);
            }
            Object[] params = new Object[argKinds.length];
            for (int i = 0; i < argKinds.length; i++) {
                params[i] = switch (argKinds[i]) {
                    case CONTEXT -> session != null ? session.getVariable(TypedStateMachine.CONTEXT_KEY) : null;
                    case TYPED_EVENT -> new TypedEvent<>(ev != null ? eventsByName.get(ev.getName()) : null, ev);
                    case EVENT_ENUM -> ev != null ? eventsByName.get(ev.getName()) : null;
                    case STATE_ENUM -> session != null ? statesByName.get(session.getCurrentState()) : null;
                    case RAW_EVENT -> ev;
                    case SESSION -> session;
                };
            }
            return method.invoke(handler, params);
        }

        Action asAction() {
            return this::invoke;
        }

        net.pilgrim.statemachine.model.Guard asGuard() {
            return (session, ev) -> Boolean.TRUE.equals(invoke(session, ev));
        }
    }
}
