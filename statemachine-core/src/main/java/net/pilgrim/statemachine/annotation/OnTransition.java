package net.pilgrim.statemachine.annotation;

import io.micronaut.context.annotation.Executable;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a state transition on a {@link StateMachine}-annotated bean.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@Repeatable(OnTransitions.class)
@Executable
public @interface OnTransition {

    /**
     * Source state enum constant name(s). Empty matches any state.
     */
    String[] from() default {};

    /**
     * Event enum constant name(s), or {@code "*"} for any event. Empty denotes an eventless (automatic) transition.
     */
    String[] on() default {};

    /**
     * Target state enum constant name. Empty denotes a targetless (internal) transition.
     */
    String to() default "";

    /**
     * Optional SCXML expression guard evaluated against session variables (e.g. {@code "ctx.amount > 100"}).
     */
    String cond() default "";

    /**
     * Optional name of a {@link Guard}-annotated boolean method on the same bean.
     */
    String guard() default "";

    /**
     * Evaluation priority (lower values are evaluated first).
     */
    int order() default 0;
}
