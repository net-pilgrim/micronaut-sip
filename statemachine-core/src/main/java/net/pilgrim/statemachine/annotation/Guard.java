package net.pilgrim.statemachine.annotation;

import io.micronaut.context.annotation.Executable;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a boolean-returning method on a {@link StateMachine} bean as a reusable transition guard,
 * referenced by name via {@link OnTransition#guard()}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@Executable
public @interface Guard {

    /**
     * Optional guard name; defaults to the annotated method's name.
     */
    String value() default "";
}
