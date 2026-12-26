package net.pilgrim.statemachine.annotation;

import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.inject.ast.ClassElement;
import io.micronaut.inject.ast.Element;
import io.micronaut.inject.ast.ElementQuery;
import io.micronaut.inject.ast.EnumElement;
import io.micronaut.inject.ast.MethodElement;
import io.micronaut.inject.visitor.TypeElementVisitor;
import io.micronaut.inject.visitor.VisitorContext;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Compile-time validator for {@link StateMachine}-annotated beans.
 * Fails compilation if {@code initial}, {@code finals}, {@code @OnTransition}, {@code @OnEntry},
 * {@code @OnExit}, or {@code @Guard} reference unknown enum constants or guards.
 */
public final class StateMachineTypeElementVisitor implements TypeElementVisitor<StateMachine, Object> {

    @Override
    public VisitorKind getVisitorKind() {
        return VisitorKind.ISOLATING;
    }

    @Override
    public void visitClass(ClassElement element, VisitorContext context) {
        AnnotationValue<StateMachine> smAnn = element.getAnnotation(StateMachine.class);
        if (smAnn == null) {
            return;
        }

        Set<String> validStates = resolveEnumConstants(smAnn, "states", element, context);
        Set<String> validEvents = resolveEnumConstants(smAnn, "events", element, context);
        if (validStates == null || validEvents == null) {
            return;
        }

        smAnn.stringValue("initial").filter(s -> !s.isBlank()).ifPresent(init -> {
            if (!validStates.contains(init.trim())) {
                context.fail("Unknown initial state '" + init + "' in @StateMachine; valid states: " + validStates, element);
            }
        });

        for (String fin : smAnn.stringValues("finals")) {
            if (!fin.isBlank() && !validStates.contains(fin.trim())) {
                context.fail("Unknown final state '" + fin + "' in @StateMachine(finals); valid states: " + validStates, element);
            }
        }

        List<MethodElement> methods = element.getEnclosedElements(ElementQuery.ALL_METHODS);

        Set<String> validGuards = new HashSet<>();
        for (MethodElement method : methods) {
            if (method.hasAnnotation(Guard.class)) {
                ClassElement ret = method.getReturnType();
                if (!ret.isAssignable(Boolean.class) && !"boolean".equals(ret.getName())) {
                    context.fail("@Guard method '" + method.getName() + "' must return boolean or Boolean", method);
                    continue;
                }
                String guardName = method.stringValue(Guard.class)
                        .filter(s -> !s.isBlank())
                        .orElse(method.getName());
                if (!validGuards.add(guardName)) {
                    context.fail("Duplicate @Guard name '" + guardName + "' on " + element.getSimpleName(), method);
                }
            }
        }

        for (MethodElement method : methods) {
            if (method.hasAnnotation(OnEntry.class)) {
                validateStateRefs(method.stringValues(OnEntry.class), validStates, "@OnEntry", method, context, true);
            }
            if (method.hasAnnotation(OnExit.class)) {
                validateStateRefs(method.stringValues(OnExit.class), validStates, "@OnExit", method, context, true);
            }
            for (AnnotationValue<OnTransition> ann : method.getAnnotationValuesByType(OnTransition.class)) {
                validateStateRefs(ann.stringValues("from"), validStates, "@OnTransition(from)", method, context, false);
                for (String ev : ann.stringValues("on")) {
                    String trimmed = ev.trim();
                    if (!trimmed.isEmpty() && !"*".equals(trimmed) && !validEvents.contains(trimmed)) {
                        context.fail("Unknown event '" + ev + "' in @OnTransition(on); valid events: " + validEvents, method);
                    }
                }
                ann.stringValue("to").filter(s -> !s.isBlank()).ifPresent(to -> {
                    if (!validStates.contains(to.trim())) {
                        context.fail("Unknown target state '" + to + "' in @OnTransition(to); valid states: " + validStates, method);
                    }
                });
                ann.stringValue("guard").filter(s -> !s.isBlank()).ifPresent(guard -> {
                    if (!validGuards.contains(guard.trim())) {
                        context.fail("Unknown @Guard '" + guard + "' in @OnTransition(guard); declared guards: " + validGuards, method);
                    }
                });
            }
        }
    }

    private Set<String> resolveEnumConstants(
            AnnotationValue<StateMachine> smAnn, String member, Element owner, VisitorContext context) {
        Optional<String> className = smAnn.stringValue(member);
        if (className.isEmpty()) {
            context.fail("@StateMachine must specify an enum for '" + member + "'", owner);
            return null;
        }
        Optional<ClassElement> ce = context.getClassElement(className.get());
        if (ce.isEmpty() || !(ce.get() instanceof EnumElement enumEl)) {
            context.fail("@StateMachine(" + member + ") must be an enum type, got: " + className.get(), owner);
            return null;
        }
        return new LinkedHashSet<>(enumEl.values());
    }

    private void validateStateRefs(
            String[] refs, Set<String> validStates, String label, Element element, VisitorContext context, boolean requireNonEmpty) {
        if (requireNonEmpty && refs.length == 0) {
            context.fail(label + " must specify at least one state", element);
            return;
        }
        for (String ref : refs) {
            if (!ref.isBlank() && !validStates.contains(ref.trim())) {
                context.fail("Unknown state '" + ref + "' in " + label + "; valid states: " + validStates, element);
            }
        }
    }
}
