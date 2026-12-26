package net.pilgrim.statemachine.typed;

import io.micronaut.core.annotation.Introspected;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TypedStateMachineTest {

    enum OrderState { CREATED, AWAITING_PAYMENT, PAID, VIP_SHIPPING, STANDARD_SHIPPING, COMPLETED, CANCELLED }

    enum OrderEvent { PLACE, PAY, PING, SHIP, TIMEOUT, ABORT }

    @Introspected
    static final class OrderCtx {
        private final boolean vip;
        private int paidAmount;
        private int pings;
        private final List<String> trace = new ArrayList<>();

        OrderCtx(boolean vip) {
            this.vip = vip;
        }

        public boolean isVip() {
            return vip;
        }

        int paidAmount() {
            return paidAmount;
        }

        int pings() {
            return pings;
        }

        List<String> trace() {
            return trace;
        }
    }

    private TypedStateMachineDefinition<OrderState, OrderEvent, OrderCtx> buildOrderDefinition() {
        TypedStateMachineBuilder<OrderState, OrderEvent, OrderCtx> b = TypedStateMachineDefinition
                .<OrderState, OrderEvent, OrderCtx>builder("typed_order", OrderState.class, OrderEvent.class)
                .initial(OrderState.CREATED)
                .finalState(OrderState.COMPLETED, OrderState.CANCELLED)
                .onEntry(OrderState.CREATED, ctx -> ctx.trace.add("EN:CREATED"))
                .onExit(OrderState.CREATED, ctx -> ctx.trace.add("EX:CREATED"))
                .onEntry(OrderState.AWAITING_PAYMENT, ctx -> ctx.trace.add("EN:AWAITING_PAYMENT"))
                .onExit(OrderState.AWAITING_PAYMENT, ctx -> ctx.trace.add("EX:AWAITING_PAYMENT"))
                .onEntry(OrderState.COMPLETED, ctx -> ctx.trace.add("EN:COMPLETED"));

        b.transition()
                .from(OrderState.CREATED)
                .on(OrderEvent.PLACE)
                .to(OrderState.AWAITING_PAYMENT)
                .perform(ctx -> ctx.trace.add("ACT:PLACE"));

        // Targetless internal transition — must not run onExit/onEntry
        b.transition()
                .from(OrderState.AWAITING_PAYMENT)
                .on(OrderEvent.PING)
                .perform(ctx -> ctx.pings++);

        // Composed guards: payload must be Integer >= 100
        b.transition()
                .from(OrderState.AWAITING_PAYMENT)
                .on(OrderEvent.PAY)
                .to(OrderState.PAID)
                .when((ctx, ev) -> ev.payloadAs(Integer.class) != null)
                .when((ctx, ev) -> ev.payloadAs(Integer.class) >= 100)
                .perform((ctx, ev) -> ctx.paidAmount = ev.payloadAs(Integer.class));

        // Eventless automatic routing using hybrid SCXML @Introspected expression
        b.transition()
                .from(OrderState.PAID)
                .to(OrderState.VIP_SHIPPING)
                .whenExpr("ctx.vip");

        b.transition()
                .from(OrderState.PAID)
                .to(OrderState.STANDARD_SHIPPING);

        b.transition()
                .from(OrderState.VIP_SHIPPING, OrderState.STANDARD_SHIPPING)
                .on(OrderEvent.SHIP)
                .to(OrderState.COMPLETED);

        b.transition()
                .from(OrderState.AWAITING_PAYMENT)
                .on(OrderEvent.TIMEOUT)
                .to(OrderState.CANCELLED);

        b.transition()
                .on(OrderEvent.ABORT)
                .to(OrderState.CANCELLED);

        return b.build();
    }

    @Test
    void fullTypedLifecycleWithGuardsInternalAndEventlessTransitions() {
        TypedStateMachineDefinition<OrderState, OrderEvent, OrderCtx> def = buildOrderDefinition();

        OrderCtx vipCtx = new OrderCtx(true);
        List<String> changes = Collections.synchronizedList(new ArrayList<>());

        TypedStateMachine<OrderState, OrderEvent, OrderCtx> fsm = def.create("ord-1", vipCtx, false);
        fsm.addListener(new TypedStateMachineListener<>() {
            @Override
            public void onStateChanged(OrderState from, OrderState to, OrderEvent ev) {
                changes.add(from + "->" + to + "(" + ev + ")");
            }
        });
        fsm.start();

        assertEquals(OrderState.CREATED, fsm.getCurrentState());
        assertTrue(fsm.fire(OrderEvent.PLACE));
        assertEquals(OrderState.AWAITING_PAYMENT, fsm.getCurrentState());

        // Targetless transition does not re-enter AWAITING_PAYMENT
        assertTrue(fsm.fire(OrderEvent.PING));
        assertEquals(1, vipCtx.pings());
        assertEquals(OrderState.AWAITING_PAYMENT, fsm.getCurrentState());

        // Guard rejects payment below 100
        assertFalse(fsm.fire(OrderEvent.PAY, 50));
        assertEquals(OrderState.AWAITING_PAYMENT, fsm.getCurrentState());

        // Guard accepts payment >= 100 and auto-routes PAID -> VIP_SHIPPING via eventless transition
        assertTrue(fsm.fire(OrderEvent.PAY, 250));
        assertEquals(250, vipCtx.paidAmount());
        assertEquals(OrderState.VIP_SHIPPING, fsm.getCurrentState());

        // Ship enters final state and terminates session
        assertTrue(fsm.fire(OrderEvent.SHIP));
        assertEquals(OrderState.COMPLETED, fsm.getCurrentState());
        assertTrue(fsm.isTerminated());

        // Microstep order: EN:CREATED -> EX:CREATED -> ACT:PLACE -> EN:AWAITING_PAYMENT -> EX:AWAITING_PAYMENT -> EN:COMPLETED
        assertEquals(
                List.of("EN:CREATED", "EX:CREATED", "ACT:PLACE", "EN:AWAITING_PAYMENT", "EX:AWAITING_PAYMENT", "EN:COMPLETED"),
                vipCtx.trace()
        );
        assertEquals(
                List.of(
                        "CREATED->AWAITING_PAYMENT(PLACE)",
                        "AWAITING_PAYMENT->PAID(PAY)",
                        "PAID->VIP_SHIPPING(null)",
                        "VIP_SHIPPING->COMPLETED(SHIP)"
                ),
                changes
        );

        // Reuse the same immutable definition for a second independent non-VIP session
        OrderCtx stdCtx = new OrderCtx(false);
        TypedStateMachine<OrderState, OrderEvent, OrderCtx> fsm2 = def.create("ord-2", stdCtx);
        fsm2.fire(OrderEvent.PLACE);
        fsm2.fire(OrderEvent.PAY, 100);
        assertEquals(OrderState.STANDARD_SHIPPING, fsm2.getCurrentState());
        assertFalse(fsm2.isTerminated());
    }

    @Test
    void typedTimersScheduleAndCancel() throws Exception {
        TypedStateMachineDefinition<OrderState, OrderEvent, OrderCtx> def = buildOrderDefinition();

        // Case 1: timer fires and terminates in CANCELLED
        CountDownLatch terminated = new CountDownLatch(1);
        TypedStateMachine<OrderState, OrderEvent, OrderCtx> fsm = def.create("timer-1", new OrderCtx(false), false);
        fsm.addListener(new TypedStateMachineListener<>() {
            @Override
            public void onTerminated() {
                terminated.countDown();
            }
        });
        fsm.start();
        fsm.fire(OrderEvent.PLACE);
        fsm.schedule(OrderEvent.TIMEOUT, Duration.ofMillis(50), "payTimeout");

        assertTrue(terminated.await(2, TimeUnit.SECONDS));
        assertEquals(OrderState.CANCELLED, fsm.getCurrentState());
        assertTrue(fsm.isTerminated());

        // Case 2: timer cancelled before firing
        TypedStateMachine<OrderState, OrderEvent, OrderCtx> fsm2 = def.create("timer-2", new OrderCtx(false));
        fsm2.fire(OrderEvent.PLACE);
        fsm2.schedule(OrderEvent.TIMEOUT, Duration.ofMillis(500), "payTimeout");
        assertEquals(1, fsm2.session().getScheduledTaskCount());
        fsm2.cancelTimer("payTimeout");
        assertEquals(0, fsm2.session().getScheduledTaskCount());
    }

    @Test
    void wildcardOnAnyTransitionMatchesAnyEvent() {
        TypedStateMachineBuilder<OrderState, OrderEvent, List<OrderEvent>> b = TypedStateMachineDefinition
                .builder(OrderState.class, OrderEvent.class);
        b.initial(OrderState.CREATED);
        b.transition()
                .from(OrderState.CREATED)
                .onAny()
                .perform((seen, ev) -> seen.add(ev.type()));

        TypedStateMachineDefinition<OrderState, OrderEvent, List<OrderEvent>> def = b.build();
        List<OrderEvent> seen = new ArrayList<>();
        TypedStateMachine<OrderState, OrderEvent, List<OrderEvent>> fsm = def.create(seen);

        assertTrue(fsm.fire(OrderEvent.PING));
        assertTrue(fsm.fire(OrderEvent.PLACE));
        assertEquals(List.of(OrderEvent.PING, OrderEvent.PLACE), seen);
        assertEquals(OrderState.CREATED, fsm.getCurrentState());
    }
}
