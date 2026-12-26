package net.pilgrim.statemachine.runtime;

import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.action.VarAction;
import net.pilgrim.statemachine.eval.ExpressionEvaluator;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.StateDefinition;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.model.Transition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Active execution runtime for an event-driven state machine.
 */
public class StateMachineSession {

    private static final Logger LOG = LoggerFactory.getLogger(StateMachineSession.class);

    private static final ScheduledExecutorService TIMER_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "statemachine-timer");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService VIRTUAL_EXECUTOR = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("statemachine-v-", 0).factory()
    );

    private final String sessionId;
    private final StateMachineDefinition definition;
    private final String stateVariable;
    private volatile String currentState;

    private final Map<String, Object> variables = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> scheduledTasks = new ConcurrentHashMap<>();
    private final List<StateMachineListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean terminated = new AtomicBoolean(false);

    private final Queue<Event> eventQueue = new ConcurrentLinkedQueue<>();
    private final Object processLock = new Object();
    private boolean isProcessing = false;
    private boolean inTargetlessTransition = false;

    public StateMachineSession(StateMachineDefinition definition) {
        this(UUID.randomUUID().toString(), definition, true);
    }

    public StateMachineSession(String sessionId, StateMachineDefinition definition) {
        this(sessionId, definition, true);
    }

    public StateMachineSession(String sessionId, StateMachineDefinition definition, boolean autoStart) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        this.definition = Objects.requireNonNull(definition, "definition must not be null");
        this.stateVariable = definition.stateVariable();
        this.currentState = definition.initialState();

        if (autoStart) {
            start();
        }
    }

    /**
     * Initializes variables/init actions and enters the initial state (running SCXML {@code <onentry>},
     * automatic eventless transitions, and final-state termination checks).
     */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        synchronized (processLock) {
            isProcessing = true;
            try {
                variables.put("sessionid", sessionId);
                variables.put(stateVariable, currentState);

                // Initialize variables
                for (VarAction var : definition.variables()) {
                    var.execute(this, null);
                }

                // Run initial actions
                for (Action action : definition.initActions()) {
                    action.execute(this, null);
                }

                // Sync initial state if updated by actions
                Object sv = variables.get(stateVariable);
                if (sv != null && !sv.toString().isBlank()) {
                    this.currentState = sv.toString();
                }

                enterState(this.currentState, null);
                drainEventQueue();
            } finally {
                isProcessing = false;
            }
        }
    }

    public String getSessionId() {
        return sessionId;
    }

    public StateMachineDefinition getDefinition() {
        return definition;
    }

    public String getCurrentState() {
        Object val = variables.get(stateVariable);
        if (val != null) {
            return val.toString();
        }
        return currentState;
    }

    public void setCurrentState(String newState) {
        String oldState = this.currentState;
        this.currentState = newState;
        variables.put(stateVariable, newState);
        if (!Objects.equals(oldState, newState)) {
            for (StateMachineListener l : listeners) {
                l.onStateChanged(oldState, newState, null);
            }
        }
    }

    public Map<String, Object> getVariables() {
        return variables;
    }

    public Object getVariable(String name) {
        return variables.get(name);
    }

    public void setVariable(String name, Object value) {
        if (value == null) {
            variables.remove(name);
        } else {
            variables.put(name, value);
        }
        if (stateVariable.equals(name) && value != null && !inTargetlessTransition) {
            setCurrentState(value.toString());
        }
    }

    /**
     * Builds the overlay evaluation scope binding {@code event$}, {@code _event},
     * and the active state for SCXML {@code In('stateId')} predicates.
     */
    public Map<String, Object> createEvalScope(Event event) {
        Map<String, Object> scope = new HashMap<>(4);
        String active = getCurrentState();
        if (active != null) {
            scope.put(ExpressionEvaluator.ACTIVE_STATE_KEY, active);
        }
        if (event != null) {
            scope.put("event$", event);
            scope.put("_event", event);
        }
        return scope;
    }

    public int getScheduledTaskCount() {
        return scheduledTasks.size();
    }

    public void addListener(StateMachineListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(StateMachineListener listener) {
        listeners.remove(listener);
    }

    public boolean isTerminated() {
        return terminated.get();
    }

    public void terminate() {
        if (terminated.compareAndSet(false, true)) {
            LOG.debug("StateMachine session {} terminated", sessionId);
            for (ScheduledFuture<?> future : scheduledTasks.values()) {
                future.cancel(true);
            }
            scheduledTasks.clear();
            eventQueue.clear();
            for (StateMachineListener l : listeners) {
                l.onTerminated();
            }
        }
    }

    /**
     * Enqueues an SCXML internal event via {@code <raise event="..."/>}.
     */
    public void raise(String eventName) {
        if (eventName != null && !eventName.isBlank()) {
            processEvent(new Event(eventName.trim(), sessionId, Collections.emptyMap()));
        }
    }

    /**
     * Enqueues an event and processes pending events in FIFO order.
     *
     * @param event the event to process
     * @return true if a transition fired for this event
     */
    public boolean processEvent(Event event) {
        if (terminated.get() || event == null) {
            return false;
        }
        if (!started.get()) {
            start();
        }

        synchronized (processLock) {
            eventQueue.offer(event);
            if (isProcessing) {
                // Event enqueued during an active transition; outer loop will process it
                return true;
            }

            isProcessing = true;
            try {
                return drainEventQueue();
            } finally {
                isProcessing = false;
            }
        }
    }

    private boolean drainEventQueue() {
        boolean matchedAny = false;
        while (!eventQueue.isEmpty()) {
            Event currentEv = eventQueue.poll();
            if (currentEv == null || terminated.get()) break;

            boolean matched = dispatchEvent(currentEv);
            if (matched) {
                matchedAny = true;
            }
            for (StateMachineListener l : listeners) {
                l.onEventProcessed(currentEv, matched);
            }
        }
        return matchedAny;
    }

    private boolean dispatchEvent(Event event) {
        String activeState = getCurrentState();
        variables.put("event$", event);
        variables.put("_event", event);

        try {
            for (Transition transition : definition.transitions()) {
                if (transition.matches(this, activeState, event, variables)) {
                    executeMatchedTransition(activeState, transition, event);
                    return true;
                }
            }
            LOG.debug("Session {}: no transition matched for event {} in state {}", sessionId, event.getName(), activeState);
            return false;
        } finally {
            variables.remove("event$");
            variables.remove("_event");
        }
    }

    private void executeMatchedTransition(String activeState, Transition transition, Event event) {
        LOG.debug("Session {}: transition matched [state={}, event={}]",
                sessionId, activeState, event != null ? event.getName() : "<eventless>");
        for (StateMachineListener l : listeners) {
            l.onTransitionFired(transition, event);
        }

        String explicitTarget = transition.target();
        boolean hasExplicitTarget = explicitTarget != null && !explicitTarget.isBlank();

        if (hasExplicitTarget) {
            // SCXML §3.13 microstep order: exit source state -> transition actions -> enter target state
            exitState(activeState, event);
            if (terminated.get()) {
                return;
            }
            for (Action action : transition.actions()) {
                action.execute(this, event);
                if (terminated.get()) {
                    return;
                }
            }
            String old = this.currentState;
            this.currentState = explicitTarget;
            variables.put(stateVariable, explicitTarget);
            if (!Objects.equals(old, explicitTarget)) {
                LOG.debug("Session {}: state transitioned from '{}' to '{}'", sessionId, old, explicitTarget);
                for (StateMachineListener l : listeners) {
                    l.onStateChanged(old, explicitTarget, event);
                }
            }
            enterState(explicitTarget, event);
        } else {
            inTargetlessTransition = true;
            try {
                transition.execute(this, event);
            } finally {
                inTargetlessTransition = false;
            }
            Object updatedState = variables.get(stateVariable);
            String newState = updatedState != null ? updatedState.toString() : null;
            if (newState != null && !newState.equals(activeState)) {
                if (!terminated.get()) {
                    exitState(activeState, event);
                }
                this.currentState = newState;
                LOG.debug("Session {}: state transitioned from '{}' to '{}'", sessionId, activeState, newState);
                for (StateMachineListener l : listeners) {
                    l.onStateChanged(activeState, newState, event);
                }
                if (!terminated.get()) {
                    enterState(newState, event);
                }
            }
        }
    }

    private void enterState(String stateId, Event triggerEvent) {
        if (terminated.get() || stateId == null) {
            return;
        }
        StateDefinition stateDef = definition.getState(stateId);
        if (stateDef == null) {
            return;
        }
        for (StateMachineListener l : listeners) {
            l.onStateEntered(stateDef.id(), stateDef.finalState());
        }
        for (Action action : stateDef.onEntry()) {
            action.execute(this, triggerEvent);
            if (terminated.get()) {
                return;
            }
        }
        if (stateDef.finalState()) {
            terminate();
            return;
        }
        // SCXML automatic (eventless) transitions evaluated immediately upon entering state
        processEventlessTransitions();
    }

    private void exitState(String stateId, Event triggerEvent) {
        if (terminated.get() || stateId == null) {
            return;
        }
        StateDefinition stateDef = definition.getState(stateId);
        if (stateDef == null) {
            return;
        }
        for (StateMachineListener l : listeners) {
            l.onStateExited(stateDef.id());
        }
        for (Action action : stateDef.onExit()) {
            action.execute(this, triggerEvent);
            if (terminated.get()) {
                return;
            }
        }
    }

    private void processEventlessTransitions() {
        int guard = 0;
        while (!terminated.get() && guard++ < 64) {
            String activeState = getCurrentState();
            Transition matched = null;
            for (Transition transition : definition.transitions()) {
                if (transition.matches(this, activeState, null, variables)) {
                    matched = transition;
                    break;
                }
            }
            if (matched == null) {
                break;
            }
            executeMatchedTransition(activeState, matched, null);
        }
    }

    public void send(String eventName, String target, String targetType, String sendId, String delay, String namelist, Event currentEvent) {
        if (terminated.get()) return;

        String resolvedEvent = resolveString(eventName, currentEvent);
        if (resolvedEvent == null || resolvedEvent.isBlank()) {
            return;
        }

        Map<String, Object> data = new HashMap<>();
        if (namelist != null && !namelist.isBlank()) {
            for (String varName : namelist.trim().split("\\s+")) {
                if (variables.containsKey(varName)) {
                    data.put(varName, variables.get(varName));
                }
            }
        }

        Event ev = new Event(resolvedEvent, sessionId, data);
        String resolvedDelay = resolveString(delay, currentEvent);
        Duration waitTime = parseDuration(resolvedDelay);

        if (waitTime.isZero() || waitTime.isNegative()) {
            processEvent(ev);
        } else {
            String sid = sendId != null ? resolveString(sendId, currentEvent) : UUID.randomUUID().toString();
            ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
            AtomicBoolean completed = new AtomicBoolean(false);
            ScheduledFuture<?> future = TIMER_SCHEDULER.schedule(() -> {
                completed.set(true);
                ScheduledFuture<?> self = holder[0];
                if (self != null) {
                    scheduledTasks.remove(sid, self);
                }
                VIRTUAL_EXECUTOR.execute(() -> processEvent(ev));
            }, waitTime.toMillis(), TimeUnit.MILLISECONDS);
            holder[0] = future;
            if (!completed.get() && !terminated.get()) {
                ScheduledFuture<?> previous = scheduledTasks.put(sid, future);
                if (previous != null) {
                    previous.cancel(false);
                }
                if (completed.get() || terminated.get()) {
                    if (scheduledTasks.remove(sid, future) && terminated.get()) {
                        future.cancel(false);
                    }
                }
            } else if (terminated.get()) {
                future.cancel(false);
            }
        }
    }

    public void cancelScheduledEvent(String sendId) {
        if (sendId != null) {
            String sid = resolveString(sendId, null);
            ScheduledFuture<?> future = scheduledTasks.remove(sid);
            if (future != null) {
                future.cancel(false);
            }
        }
    }

    public void executeScript(String script, Event event) {
        if (script == null || script.isBlank()) return;
        Map<String, Object> evalScope = createEvalScope(event);
        String[] lines = script.split("[;\\n]+");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("//")) continue;
            int eq = findAssignmentEquals(trimmed);
            if (eq > 0) {
                String varName = trimmed.substring(0, eq).trim();
                if (varName.startsWith("var ") || varName.startsWith("let ") || varName.startsWith("const ")) {
                    varName = varName.substring(varName.indexOf(' ') + 1).trim();
                }
                String expr = trimmed.substring(eq + 1).trim();
                Object val = ExpressionEvaluator.evaluate(expr, variables, evalScope);
                setVariable(varName, val);
            } else {
                ExpressionEvaluator.evaluate(trimmed, variables, evalScope);
            }
        }
    }

    /**
     * Finds a top-level single '=' assignment operator outside string literals and parentheses/brackets,
     * ignoring comparison operators (==, ===, !=, !==, <=, >=).
     */
    public static int findAssignmentEquals(String statement) {
        boolean inSingle = false;
        boolean inDouble = false;
        int depth = 0;
        for (int i = 0; i < statement.length(); i++) {
            char c = statement.charAt(i);
            if (c == '\\' && (inSingle || inDouble)) {
                i++;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble) {
                if (c == '(' || c == '[') {
                    depth++;
                } else if (c == ')' || c == ']') {
                    depth--;
                } else if (c == '=' && depth == 0) {
                    char prev = i > 0 ? statement.charAt(i - 1) : 0;
                    char next = i + 1 < statement.length() ? statement.charAt(i + 1) : 0;
                    if (prev != '=' && prev != '!' && prev != '<' && prev != '>' && next != '=') {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private String resolveString(String exprOrLiteral, Event currentEvent) {
        if (exprOrLiteral == null) return null;
        String s = exprOrLiteral.trim();
        if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))) {
            return s.substring(1, s.length() - 1);
        }
        if (s.matches("(?i)\\d+(?:\\.\\d+)?(?:ms|s|m)")) {
            return s;
        }
        try {
            Object eval = ExpressionEvaluator.evaluate(s, variables, createEvalScope(currentEvent));
            return eval != null ? eval.toString() : s;
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    public static Duration parseDuration(String s) {
        if (s == null || s.isBlank()) {
            return Duration.ZERO;
        }
        String str = s.trim().toLowerCase();
        try {
            if (str.endsWith("ms")) {
                long ms = Long.parseLong(str.substring(0, str.length() - 2).trim());
                return Duration.ofMillis(ms);
            } else if (str.endsWith("s")) {
                long sec = Long.parseLong(str.substring(0, str.length() - 1).trim());
                return Duration.ofSeconds(sec);
            } else if (str.endsWith("m")) {
                long min = Long.parseLong(str.substring(0, str.length() - 1).trim());
                return Duration.ofMinutes(min);
            } else {
                long ms = Long.parseLong(str);
                return Duration.ofMillis(ms);
            }
        } catch (NumberFormatException e) {
            return Duration.ZERO;
        }
    }
}
