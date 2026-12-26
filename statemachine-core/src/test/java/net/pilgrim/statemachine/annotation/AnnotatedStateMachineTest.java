package net.pilgrim.statemachine.annotation;

import io.micronaut.context.BeanContext;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.statemachine.typed.TypedEvent;
import net.pilgrim.statemachine.typed.TypedStateMachine;
import net.pilgrim.statemachine.typed.TypedStateMachineDefinition;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnnotatedStateMachineTest {

    enum TicketState { OPEN, IN_PROGRESS, ESCALATED, RESOLVED, CLOSED }

    enum TicketEvent { ASSIGN, COMMENT, RESOLVE, REOPEN, CLOSE }

    static final class TicketCtx {
        final boolean urgent;
        int comments;
        final List<String> log = new ArrayList<>();

        TicketCtx(boolean urgent) {
            this.urgent = urgent;
        }
    }

    @StateMachine(
            id = "ticket_flow",
            states = TicketState.class,
            events = TicketEvent.class,
            initial = "OPEN",
            finals = {"CLOSED"}
    )
    static class TicketWorkflowBean {

        @OnEntry("OPEN")
        void onOpen(TicketCtx ctx) {
            ctx.log.add("EN:OPEN");
        }

        @OnExit("OPEN")
        void onLeaveOpen(TicketCtx ctx, TicketState current) {
            ctx.log.add("EX:" + current);
        }

        @Guard
        boolean isUrgent(TicketCtx ctx) {
            return ctx.urgent;
        }

        @Guard("hasComment")
        boolean checkHasComment(TypedEvent<TicketEvent> event) {
            String note = event.payloadAs(String.class);
            return note != null && !note.isBlank();
        }

        // Higher priority (order = 1) guarded branch
        @OnTransition(from = "OPEN", on = "ASSIGN", to = "ESCALATED", guard = "isUrgent", order = 1)
        void assignUrgent(TicketCtx ctx, TicketEvent event) {
            ctx.log.add("ASSIGN_URGENT:" + event);
        }

        // Fallback branch (order = 2)
        @OnTransition(from = "OPEN", on = "ASSIGN", to = "IN_PROGRESS", order = 2)
        void assignNormal(TicketCtx ctx) {
            ctx.log.add("ASSIGN_NORMAL");
        }

        // Targetless guarded transition
        @OnTransition(from = {"IN_PROGRESS", "ESCALATED"}, on = "COMMENT", guard = "hasComment")
        void addComment(TicketCtx ctx, TypedEvent<TicketEvent> event) {
            ctx.comments++;
            ctx.log.add("COMMENT:" + event.payloadAs(String.class));
        }

        // Repeatable @OnTransition on the same method
        @OnTransition(from = "IN_PROGRESS", on = "RESOLVE", to = "RESOLVED")
        @OnTransition(from = "ESCALATED", on = "RESOLVE", to = "RESOLVED")
        void resolve(TicketCtx ctx, StateMachineSession session) {
            ctx.log.add("RESOLVED:" + session.getSessionId());
        }

        // Eventless automatic transition: RESOLVED -> CLOSED
        @OnTransition(from = "RESOLVED", to = "CLOSED")
        void autoClose(TicketCtx ctx) {
            ctx.log.add("AUTO_CLOSE");
        }

        @OnEntry("CLOSED")
        void onClosed(TicketCtx ctx) {
            ctx.log.add("EN:CLOSED");
        }
    }

    @StateMachine(states = TicketState.class, events = TicketEvent.class, initial = "NO_SUCH_STATE")
    static class BadInitialBean {
    }

    @StateMachine(states = TicketState.class, events = TicketEvent.class)
    static class BadGuardRefBean {
        @OnTransition(from = "OPEN", on = "ASSIGN", to = "IN_PROGRESS", guard = "missingGuard")
        void handle() {}
    }

    @StateMachine(states = TicketState.class, events = TicketEvent.class)
    static class BadGuardReturnBean {
        @Guard
        String notABoolean() {
            return "nope";
        }
    }

    @Test
    void annotatedBeanExecutesZeroReflectionViaMicronautBeanContext() {
        try (BeanContext ctx = BeanContext.run()) {
            AnnotatedStateMachineFactory factory = ctx.getBean(AnnotatedStateMachineFactory.class);

            // Urgent ticket takes order=1 guarded branch
            TicketCtx urgentCtx = new TicketCtx(true);
            TypedStateMachine<TicketState, TicketEvent, TicketCtx> fsm1 =
                    factory.create(TicketWorkflowBean.class, "t-1", urgentCtx);

            assertEquals(TicketState.OPEN, fsm1.getCurrentState());
            assertTrue(fsm1.fire(TicketEvent.ASSIGN));
            assertEquals(TicketState.ESCALATED, fsm1.getCurrentState());

            // Blank comment rejected by named @Guard("hasComment")
            assertFalse(fsm1.fire(TicketEvent.COMMENT, "   "));
            assertEquals(0, urgentCtx.comments);

            // Non-blank comment accepted as targetless transition
            assertTrue(fsm1.fire(TicketEvent.COMMENT, "investigating"));
            assertEquals(1, urgentCtx.comments);
            assertEquals(TicketState.ESCALATED, fsm1.getCurrentState());

            // Resolve -> eventless autoClose -> CLOSED (final) -> terminates
            assertTrue(fsm1.fire(TicketEvent.RESOLVE));
            assertEquals(TicketState.CLOSED, fsm1.getCurrentState());
            assertTrue(fsm1.isTerminated());
            assertEquals(
                    List.of("EN:OPEN", "EX:OPEN", "ASSIGN_URGENT:ASSIGN", "COMMENT:investigating", "RESOLVED:t-1", "AUTO_CLOSE", "EN:CLOSED"),
                    urgentCtx.log
            );

            // Normal ticket reuses cached definition and takes order=2 fallback branch
            TypedStateMachineDefinition<TicketState, TicketEvent, TicketCtx> def1 = factory.getDefinition(TicketWorkflowBean.class);
            TypedStateMachineDefinition<TicketState, TicketEvent, TicketCtx> def2 = factory.getDefinition(TicketWorkflowBean.class);
            assertSame(def1, def2);

            TicketCtx normalCtx = new TicketCtx(false);
            TypedStateMachine<TicketState, TicketEvent, TicketCtx> fsm2 =
                    factory.create(TicketWorkflowBean.class, "t-2", normalCtx);
            assertTrue(fsm2.fire(TicketEvent.ASSIGN));
            assertEquals(TicketState.IN_PROGRESS, fsm2.getCurrentState());
            assertTrue(fsm2.fire(TicketEvent.RESOLVE));
            assertEquals(TicketState.CLOSED, fsm2.getCurrentState());
            assertTrue(fsm2.isTerminated());
        }
    }

    @Test
    void invalidAnnotationReferencesFailFast() {
        try (BeanContext ctx = BeanContext.run()) {
            AnnotatedStateMachineFactory factory = ctx.getBean(AnnotatedStateMachineFactory.class);

            IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
                    () -> factory.getDefinition(BadInitialBean.class));
            assertTrue(ex1.getMessage().contains("NO_SUCH_STATE"));

            IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
                    () -> factory.getDefinition(BadGuardRefBean.class));
            assertTrue(ex2.getMessage().contains("missingGuard"));

            IllegalArgumentException ex3 = assertThrows(IllegalArgumentException.class,
                    () -> factory.getDefinition(BadGuardReturnBean.class));
            assertTrue(ex3.getMessage().contains("boolean"));
        }
    }
}
