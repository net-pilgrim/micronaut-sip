package net.pilgrim.vxml.runtime;

import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.StateDefinition;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.model.Transition;
import net.pilgrim.statemachine.runtime.StateMachineListener;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.vxml.ast.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * VoiceXML 3.0 Data-Flow-Presentation (DFP) statechart controller backed by
 * {@code :statemachine-core} ({@link StateMachineDefinition} and {@link StateMachineSession}).
 */
final class VxmlDfpFlowController {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlDfpFlowController.class);

    interface Host {
        String getCallId();
        VxmlSession.State getState();
        void setState(VxmlSession.State newState);
        void emit(VxmlTraceEvent.Type type, Map<String, Object> attributes);
        void executeExecutablesAsync(List<VxmlExecutable> executables, int startIndex, java.util.function.Consumer<VxmlExecutableRunner.FlowControl> onComplete);
        void handleGoto(String target);
        void transitionToFormAndRun(VxmlForm form);
        void terminate();
    }

    private final Host host;
    private final VxmlScopeManager scopes;

    private volatile VxmlState currentFlowState;
    private volatile StateMachineSession flowStateMachine;

    VxmlDfpFlowController(Host host, VxmlScopeManager scopes) {
        this.host = host;
        this.scopes = scopes;
    }

    VxmlState getCurrentFlowState() {
        return currentFlowState;
    }

    StateMachineSession getFlowStateMachine() {
        return flowStateMachine;
    }

    void clearFlowState() {
        this.currentFlowState = null;
    }

    void start(VxmlDocument doc, VxmlState initialState) {
        if (host.getState() == VxmlSession.State.TERMINATED || initialState == null) {
            return;
        }
        Map<String, StateDefinition> smStates = new LinkedHashMap<>();
        List<Transition> smTransitions = new ArrayList<>();

        for (VxmlState vxmlState : doc.getStates()) {
            List<Action> onEntryActions = vxmlState.getOnEntry().isEmpty()
                    ? List.of()
                    : List.of(wrapVxmlExecutables(vxmlState.getOnEntry(), true));
            List<Action> onExitActions = vxmlState.getOnExit().isEmpty()
                    ? List.of()
                    : List.of(wrapVxmlExecutables(vxmlState.getOnExit(), false));
            smStates.put(vxmlState.getId(), new StateDefinition(
                    vxmlState.getId(), vxmlState.isFinalState(), onEntryActions, onExitActions));

            for (VxmlTransition tr : vxmlState.getTransitions()) {
                List<Action> trActions = tr.getExecutables().isEmpty()
                        ? List.of()
                        : List.of(wrapVxmlExecutables(tr.getExecutables(), false));
                smTransitions.add(new Transition(
                        tr.getEvent(),
                        vxmlState.getId(),
                        tr.getTarget(),
                        tr.getCond(),
                        trActions
                ));
            }
        }

        StateMachineDefinition def = new StateMachineDefinition(
                host.getCallId(),
                initialState.getId(),
                "current_state",
                List.of(),
                List.of(),
                smTransitions,
                smStates
        );

        StateMachineSession sm = new StateMachineSession(host.getCallId(), def, false);
        scopes.syncToStateMachine(sm);

        sm.addListener(new StateMachineListener() {
            @Override
            public void onStateEntered(String stateId, boolean finalState) {
                currentFlowState = doc.findState(stateId).orElse(null);
                host.emit(VxmlTraceEvent.Type.STATE_ENTER, Map.of("stateId", stateId, "final", finalState));
            }

            @Override
            public void onStateExited(String stateId) {
                host.emit(VxmlTraceEvent.Type.STATE_EXIT, Map.of("stateId", stateId));
            }

            @Override
            public void onStateChanged(String fromState, String toState, Event triggerEvent) {
                host.emit(VxmlTraceEvent.Type.STATE_TRANSITION, Map.of(
                        "from", fromState != null ? fromState : "",
                        "to", toState != null ? toState : "",
                        "event", triggerEvent != null && triggerEvent.getName() != null ? triggerEvent.getName() : ""));
                if (doc.findState(toState).isEmpty()) {
                    Optional<VxmlForm> nextForm = doc.findForm(toState);
                    if (nextForm.isPresent()) {
                        flowStateMachine = null;
                        currentFlowState = null;
                        host.transitionToFormAndRun(nextForm.get());
                    } else {
                        LOG.warn("VoiceXML 3.0 transition target '{}' not found for Call-ID: {}", toState, host.getCallId());
                        host.terminate();
                    }
                }
            }

            @Override
            public void onTerminated() {
                host.terminate();
            }
        });

        this.flowStateMachine = sm;
        host.setState(VxmlSession.State.RUNNING);
        sm.start();

        if (!sm.isTerminated()
                && host.getState() != VxmlSession.State.TERMINATED
                && host.getState() != VxmlSession.State.PLAYING_PROMPT
                && flowStateMachine == sm) {
            host.setState(VxmlSession.State.WAITING_FOR_EVENT);
        }
    }

    private Action wrapVxmlExecutables(List<VxmlExecutable> executables, boolean emitPromptDoneOnAsyncFinish) {
        return (smSession, ev) -> {
            if (host.getState() == VxmlSession.State.TERMINATED) {
                return;
            }
            if (ev != null) {
                scopes.dialogScope().put("_event", ev.getName());
                Object data = ev.getProperty("data");
                if (data != null) {
                    scopes.dialogScope().put("_eventData", data);
                }
            }
            AtomicBoolean completedSync = new AtomicBoolean(false);
            host.executeExecutablesAsync(executables, 0, control -> {
                scopes.syncToStateMachine(smSession);
                if (control.isExit() || control.isReturn()) {
                    smSession.terminate();
                } else if (control.isGoto()) {
                    host.handleGoto(control.getGotoTarget());
                } else if (!completedSync.get()
                        && emitPromptDoneOnAsyncFinish
                        && !smSession.isTerminated()
                        && host.getState() != VxmlSession.State.TERMINATED) {
                    host.setState(VxmlSession.State.WAITING_FOR_EVENT);
                    smSession.processEvent(new Event("prompt.done", host.getCallId(), Map.of()));
                }
            });
            completedSync.set(true);
            scopes.syncToStateMachine(smSession);
        };
    }

    boolean sendEvent(String eventName, Object eventData) {
        StateMachineSession sm = this.flowStateMachine;
        if (host.getState() == VxmlSession.State.TERMINATED || sm == null || sm.isTerminated() || eventName == null) {
            return false;
        }
        scopes.dialogScope().put("_event", eventName);
        if (eventData != null) {
            scopes.dialogScope().put("_eventData", eventData);
        } else {
            scopes.dialogScope().remove("_eventData");
        }
        scopes.syncToStateMachine(sm);

        Event.Builder evBuilder = Event.builder(eventName).source(host.getCallId());
        if (eventData != null) {
            evBuilder.param("data", eventData);
        }
        boolean matched = sm.processEvent(evBuilder.build());
        if (!sm.isTerminated()
                && host.getState() != VxmlSession.State.TERMINATED
                && host.getState() != VxmlSession.State.PLAYING_PROMPT
                && flowStateMachine == sm) {
            host.setState(VxmlSession.State.WAITING_FOR_EVENT);
        }
        return matched;
    }

    boolean forwardSend(VxmlSend sendNode, String eventName) {
        StateMachineSession sm = this.flowStateMachine;
        if (sm != null && !sm.isTerminated()) {
            scopes.syncToStateMachine(sm);
            sm.send(eventName, sendNode.getTarget(), sendNode.getTargetType(),
                    sendNode.getSendId(), sendNode.getDelay(), sendNode.getNamelist(), null);
            return true;
        }
        return false;
    }

    void cancelScheduledEvent(String sendId) {
        StateMachineSession sm = this.flowStateMachine;
        if (sm != null && sendId != null) {
            sm.cancelScheduledEvent(sendId);
        }
    }

    void terminate() {
        StateMachineSession sm = this.flowStateMachine;
        if (sm != null) {
            this.flowStateMachine = null;
            sm.terminate();
        }
        this.currentFlowState = null;
    }
}
