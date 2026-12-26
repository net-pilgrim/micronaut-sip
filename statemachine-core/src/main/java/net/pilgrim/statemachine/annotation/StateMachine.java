package net.pilgrim.statemachine.annotation;

import io.micronaut.context.annotation.DefaultScope;
import io.micronaut.context.annotation.Executable;
import jakarta.inject.Singleton;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Micronaut bean as a declarative typed state machine definition.
 * Handler methods use {@link OnTransition}, {@link OnEntry}, {@link OnExit}, and {@link Guard},
 * bound at compile time via Micronaut AOT {@link Executable} (zero runtime reflection).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Singleton
@DefaultScope(Singleton.class)
@Executable(processOnStartup = true)
public @interface StateMachine {

    /**
     * Optional state machine identifier; defaults to the annotated class's simple name.
     */
    String id() default "";

    /**
     * Enum type defining valid states.
     */
    Class<? extends Enum<?>> states();

    /**
     * Enum type defining valid events.
     */
    Class<? extends Enum<?>> events();

    /**
     * Initial state enum constant name; defaults to the first constant of {@link #states()}.
     */
    String initial() default "";

    /**
     * Terminal (final) state enum constant names that terminate the session upon entry.
     */
    String[] finals() default {};
}
