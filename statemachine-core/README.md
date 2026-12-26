# Core State Machine (`statemachine-core`)

A lightweight, zero-reflection, event-driven state machine engine for **Java 25** and **Micronaut 5**. Supports three authoring styles on top of one immutable blueprint (`StateMachineDefinition`) and one thread-safe execution runtime (`StateMachineSession`):

1. **W3C SCXML 1.0 / XML** — parse and execute `<scxml>`, `<statemachine>`, or `<ccxml>` documents with an embedded ECMAScript-style expression evaluator and extensible custom XML action tags.
2. **Typed Fluent Java Builder** — strongly typed enum states/events, typed context objects, composed lambda guards, and virtual-thread timers.
3. **Micronaut AOT Annotations** — declarative `@StateMachine`, `@OnTransition`, `@OnEntry`, `@OnExit`, and `@Guard` beans bound at compile time via Micronaut `@Executable` (zero runtime reflection, GraalVM native-image friendly) with optional compile-time enum/guard validation.

---

## Architecture

```mermaid
flowchart LR
    XML["XML / SCXML Document<br/>StateMachineParser"] --> DEF
    BUILDER["Typed Fluent Java API<br/>TypedStateMachineBuilder"] --> DEF
    ANN["@StateMachine Bean<br/>AnnotatedStateMachineFactory<br/>(Micronaut AOT @Executable)"] --> DEF

    DEF["Immutable Blueprint<br/>StateMachineDefinition /<br/>TypedStateMachineDefinition"]

    DEF --> S1["StateMachineSession /<br/>TypedStateMachine #1"]
    DEF --> S2["StateMachineSession /<br/>TypedStateMachine #N"]

    S1 --> RT["FIFO Event Queue + processLock<br/>onExit -> actions -> onEntry<br/>Virtual-Thread Timers (send/cancel)"]
```

- **Blueprint vs. Session separation**: Build or parse a definition once and share it safely across thousands of concurrent sessions.
- **Session thread safety**: `StateMachineSession.processEvent` serializes concurrent callers and timer callbacks through an internal FIFO queue and lock.
- **Minimal footprint**: Runtime dependencies are `io.micronaut:micronaut-core` (plus `micronaut-inject`) and `org.slf4j:slf4j-api`. Bean property access in expressions uses Micronaut compile-time `@Introspected` (`BeanIntrospector`).

---

## Gradle Setup

```groovy
dependencies {
    implementation("net.pilgrim:statemachine-core:<version>")

    // Optional: enables compile-time validation of @StateMachine state/event/@Guard names
    annotationProcessor("net.pilgrim:statemachine-core:<version>")
}
```

In a multi-module build within this repository:

```groovy
dependencies {
    implementation(project(":statemachine-core"))
    annotationProcessor(project(":statemachine-core")) // optional compile-time validation
}
```

---

## Quick Start

### 1. SCXML / XML Engine

```java
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.parser.StateMachineParser;
import net.pilgrim.statemachine.runtime.StateMachineSession;

String scxml = """
        <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" initial="waiting">
          <datamodel>
            <data id="outcome" expr="''"/>
          </datamodel>

          <state id="waiting">
            <onentry>
              <send event="idle.timeout" delay="60ms" id="t1"/>
            </onentry>
            <transition event="user.ack" target="acknowledged">
              <cancel sendid="t1"/>
            </transition>
            <transition event="idle.timeout" target="timed_out"/>
          </state>

          <final id="acknowledged">
            <onentry><assign location="outcome" expr="'ok'"/></onentry>
          </final>
          <final id="timed_out">
            <onentry><assign location="outcome" expr="'timeout'"/></onentry>
          </final>
        </scxml>
        """;

StateMachineParser parser = new StateMachineParser();
// Optional: register custom domain XML tags (e.g., CCXML/VXML actions)
// parser.registerActionParser("mytag", el -> (session, ev) -> ...);

StateMachineDefinition def = parser.parse(scxml);
StateMachineSession session = new StateMachineSession("sess-1", def);

session.processEvent(new Event("user.ack"));
// session.getCurrentState() -> "acknowledged", session.isTerminated() -> true
```

Supported XML elements: `<scxml>`, `<statemachine>`, `<ccxml>`, `<datamodel>`/`<data>`, `<var>`, `<state>`, `<final>`, `<onentry>`, `<onexit>`, `<eventprocessor>`, `<transition>` (eventless, wildcard `*`, prefix `foo.*`, space-separated states/events, `cond`), `<assign>`, `<if>`/`<elseif>`/`<else>`, `<script>`, `<raise>`, `<send delay="..." sendid="..."/>`, `<cancel>`, `<log>`, `<exit>`.

---

### 2. Typed Fluent Java Builder

```java
import io.micronaut.core.annotation.Introspected;
import net.pilgrim.statemachine.typed.*;
import java.time.Duration;

enum OrderState { CREATED, AWAITING_PAYMENT, PAID, VIP_SHIPPING, STANDARD_SHIPPING, COMPLETED, CANCELLED }
enum OrderEvent { PLACE, PAY, PING, SHIP, TIMEOUT }

@Introspected
final class OrderCtx {
    final boolean vip;
    int paidAmount;
    OrderCtx(boolean vip) { this.vip = vip; }
    public boolean isVip() { return vip; }
}

TypedStateMachineBuilder<OrderState, OrderEvent, OrderCtx> builder = TypedStateMachineDefinition
        .<OrderState, OrderEvent, OrderCtx>builder("order_flow", OrderState.class, OrderEvent.class)
        .initial(OrderState.CREATED)
        .finalState(OrderState.COMPLETED, OrderState.CANCELLED)
        .onEntry(OrderState.AWAITING_PAYMENT, ctx -> { /* entry hook */ });

builder.transition()
        .from(OrderState.CREATED)
        .on(OrderEvent.PLACE)
        .to(OrderState.AWAITING_PAYMENT);

// Targetless (internal) transition — does not run onExit/onEntry
builder.transition()
        .from(OrderState.AWAITING_PAYMENT)
        .on(OrderEvent.PING)
        .perform(ctx -> { /* heartbeat */ });

// Composed guards (ANDed) + typed payload
builder.transition()
        .from(OrderState.AWAITING_PAYMENT)
        .on(OrderEvent.PAY)
        .to(OrderState.PAID)
        .when((ctx, ev) -> ev.payloadAs(Integer.class) != null)
        .when((ctx, ev) -> ev.payloadAs(Integer.class) >= 100)
        .perform((ctx, ev) -> ctx.paidAmount = ev.payloadAs(Integer.class));

// Eventless automatic transition using hybrid @Introspected SCXML expression
builder.transition().from(OrderState.PAID).to(OrderState.VIP_SHIPPING).whenExpr("ctx.vip");
builder.transition().from(OrderState.PAID).to(OrderState.STANDARD_SHIPPING);

builder.transition().from(OrderState.VIP_SHIPPING, OrderState.STANDARD_SHIPPING).on(OrderEvent.SHIP).to(OrderState.COMPLETED);
builder.transition().from(OrderState.AWAITING_PAYMENT).on(OrderEvent.TIMEOUT).to(OrderState.CANCELLED);

TypedStateMachineDefinition<OrderState, OrderEvent, OrderCtx> def = builder.build();

TypedStateMachine<OrderState, OrderEvent, OrderCtx> fsm = def.create("ord-1", new OrderCtx(true));
fsm.fire(OrderEvent.PLACE);
fsm.schedule(OrderEvent.TIMEOUT, Duration.ofSeconds(30), "payTimeout");
fsm.fire(OrderEvent.PAY, 250);
fsm.cancelTimer("payTimeout");
fsm.fire(OrderEvent.SHIP); // enters COMPLETED (final) -> fsm.isTerminated() == true
```

---

### 3. Declarative Micronaut AOT Annotations

```java
import net.pilgrim.statemachine.annotation.*;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.statemachine.typed.TypedEvent;

enum TicketState { OPEN, IN_PROGRESS, ESCALATED, RESOLVED, CLOSED }
enum TicketEvent { ASSIGN, COMMENT, RESOLVE }

final class TicketCtx {
    final boolean urgent;
    int comments;
    TicketCtx(boolean urgent) { this.urgent = urgent; }
}

@StateMachine(
        id = "ticket_flow",
        states = TicketState.class,
        events = TicketEvent.class,
        initial = "OPEN",
        finals = {"CLOSED"}
)
public class TicketWorkflow {

    @Guard
    boolean isUrgent(TicketCtx ctx) {
        return ctx.urgent;
    }

    @Guard("hasComment")
    boolean checkComment(TypedEvent<TicketEvent> event) {
        String note = event.payloadAs(String.class);
        return note != null && !note.isBlank();
    }

    @OnTransition(from = "OPEN", on = "ASSIGN", to = "ESCALATED", guard = "isUrgent", order = 1)
    void assignUrgent(TicketCtx ctx, TicketEvent event) { }

    @OnTransition(from = "OPEN", on = "ASSIGN", to = "IN_PROGRESS", order = 2)
    void assignNormal(TicketCtx ctx) { }

    @OnTransition(from = {"IN_PROGRESS", "ESCALATED"}, on = "COMMENT", guard = "hasComment")
    void recordComment(TicketCtx ctx, TypedEvent<TicketEvent> event) {
        ctx.comments++;
    }

    @OnTransition(from = "IN_PROGRESS", on = "RESOLVE", to = "RESOLVED")
    @OnTransition(from = "ESCALATED", on = "RESOLVE", to = "RESOLVED")
    void resolve(TicketCtx ctx, StateMachineSession session) { }

    @OnTransition(from = "RESOLVED", to = "CLOSED")
    void autoClose(TicketCtx ctx) { }

    @OnEntry("CLOSED")
    void onClosed(TicketCtx ctx) { }
}
```

Create sessions from the injected `AnnotatedStateMachineFactory`:

```java
TypedStateMachine<TicketState, TicketEvent, TicketCtx> fsm =
        factory.create(TicketWorkflow.class, "ticket-42", new TicketCtx(true));
fsm.fire(TicketEvent.ASSIGN);
fsm.fire(TicketEvent.COMMENT, "investigating");
fsm.fire(TicketEvent.RESOLVE);
```

#### Supported Handler Parameters

Any `@OnTransition`, `@OnEntry`, `@OnExit`, or `@Guard` method may declare zero parameters or any subset/order of:

| Parameter Type | Injected Value |
| :--- | :--- |
| Context type `C` | Session context passed to `create(...)` (also exposed as session variable `ctx`) |
| `TypedEvent<E>` | Typed event wrapper (`type()`, `payload()`, `payloadAs(...)`, `data()`, `raw()`) |
| Event enum `E` | Triggering event enum constant (`null` for eventless transitions / initial `onEntry`) |
| State enum `S` | Current active state enum constant |
| `Event` | Underlying raw SCXML `Event` |
| `StateMachineSession` | Underlying session (for raw variables, `send`/`cancel`, `raise`, `terminate`) |

#### Validation

- **Always on (fail-fast)**: `AnnotatedStateMachineFactory` validates `initial`, `finals`, `from`, `to`, `on`, `@OnEntry`, `@OnExit`, and `@Guard` names/return types when building the cached blueprint.
- **Compile-time (opt-in)**: Adding `:statemachine-core` to `annotationProcessor` activates `StateMachineTypeElementVisitor`, failing `javac` on any typo in state/event/guard names.

---

## Runtime Semantics Cheat Sheet

| Behavior | Details |
| :--- | :--- |
| **Microstep order** | Explicit target transitions execute `onExit(source)` $\to$ transition actions $\to$ `onEntry(target)` $\to$ final-state termination check $\to$ eventless transitions (capped at 64 hops). |
| **Targetless transitions** | Omitting `target` / `.to(...)` executes transition actions without exiting or re-entering the active state. |
| **Eventless transitions** | Omitting `event` / `.on(...)` evaluates automatically right after entering a state. |
| **Wildcard events** | `event="*"` / `.onAny()` / `on = {"*"}` matches any non-null event; XML also supports dot-prefix patterns (`foo.*`). |
| **Timers** | `<send delay="..." sendid="..."/>` and `TypedStateMachine.schedule(...)` schedule on a shared daemon timer and dispatch onto **Java Virtual Threads**; `<cancel>` / `cancelTimer(...)` and `terminate()` cancel pending timers. |
| **Expressions** | `ExpressionEvaluator` is a zero-dependency recursive-descent evaluator supporting ECMAScript-style operators, `In('stateId')`, arrays, maps, W3C DOM traversal, and `@Introspected` beans (including `ctx` in typed sessions). |

---

## Testing

```bash
./gradlew :statemachine-core:test
```

Test suites:
- `ScxmlConformanceTest` — SCXML 1.0 `<datamodel>`, `<onentry>`/`<onexit>`, `<raise>`, `<log>`, eventless transitions, `<send delay>`/`<cancel>`, and virtual-thread dispatch.
- `OrderWorkflowTest` — standalone XML workflow and timeout cancellation.
- `ExpressionEvaluatorTest` — expression grammar, operators, arrays, DOM, and `@Introspected` resolution.
- `TypedStateMachineTest` — fluent builder, composed guards, hybrid `whenExpr`, targetless/eventless/wildcard transitions, typed timers, and multi-session isolation.
- `AnnotatedStateMachineTest` — Micronaut `BeanContext` discovery, repeatable `@OnTransition`, `order` priority, `@Guard`, parameter injection, definition caching, and fail-fast validation.
