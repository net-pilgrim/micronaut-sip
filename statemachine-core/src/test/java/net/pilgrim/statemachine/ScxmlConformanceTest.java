package net.pilgrim.statemachine;

import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.parser.StateMachineParser;
import net.pilgrim.statemachine.runtime.StateMachineListener;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Conformance tests for W3C SCXML 1.0 capabilities in {@code :statemachine-core}:
 * {@code <scxml>}, {@code <datamodel>}/{@code <data>}, {@code <state>}/{@code <final>},
 * {@code <onentry>}/{@code <onexit>}, {@code <assign location>}, {@code <raise>},
 * {@code <log>}, eventless transitions, and delayed {@code <send>}/{@code <cancel>}.
 */
class ScxmlConformanceTest {

    private final StateMachineParser parser = new StateMachineParser();

    @Test
    void testScxmlDataModelOnEntryOnExitRaiseEventlessAndFinal() {
        String scxml = """
                <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" name="auth_flow">
                  <datamodel>
                    <data id="log" expr="''"/>
                    <data id="attempts" expr="0"/>
                  </datamodel>

                  <state id="start">
                    <onentry>
                      <assign location="log" expr="log + 'EN:start;'"/>
                      <raise event="begin"/>
                    </onentry>
                    <onexit>
                      <assign location="log" expr="log + 'EX:start;'"/>
                    </onexit>
                    <transition event="begin" target="check">
                      <assign location="attempts" expr="attempts + 1"/>
                      <log label="auth" expr="'attempt ' + attempts"/>
                    </transition>
                  </state>

                  <state id="check">
                    <onentry>
                      <assign location="log" expr="log + 'EN:check;'"/>
                    </onentry>
                    <transition cond="attempts >= 1" target="authenticated"/>
                  </state>

                  <final id="authenticated">
                    <onentry>
                      <assign location="log" expr="log + 'FINAL:authenticated;'"/>
                    </onentry>
                  </final>
                </scxml>
                """;

        StateMachineDefinition def = parser.parse(scxml);
        assertEquals("start", def.initialState());
        assertEquals(3, def.states().size());
        assertTrue(def.getState("authenticated").finalState());

        List<String> entered = Collections.synchronizedList(new ArrayList<>());
        List<String> exited = Collections.synchronizedList(new ArrayList<>());

        StateMachineSession session = new StateMachineSession("scxml-1", def, false);
        session.addListener(new StateMachineListener() {
            @Override
            public void onStateEntered(String stateId, boolean finalState) {
                entered.add(stateId);
            }
            @Override
            public void onStateExited(String stateId) {
                exited.add(stateId);
            }
        });

        session.start();

        assertTrue(session.isTerminated());
        assertEquals("authenticated", session.getCurrentState());
        assertEquals(List.of("start", "check", "authenticated"), entered);
        assertEquals(List.of("start", "check"), exited);
        assertEquals("EN:start;EX:start;EN:check;FINAL:authenticated;", session.getVariable("log"));
    }

    @Test
    void testScxmlDelayedSendAndCancel() throws Exception {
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
                    <onentry>
                      <assign location="outcome" expr="'ok'"/>
                    </onentry>
                  </final>

                  <final id="timed_out">
                    <onentry>
                      <assign location="outcome" expr="'timeout'"/>
                    </onentry>
                  </final>
                </scxml>
                """;

        // Case 1: Let delayed <send delay="60ms"/> fire
        StateMachineSession timeoutSession = new StateMachineSession(parser.parse(scxml));
        assertEquals("waiting", timeoutSession.getCurrentState());
        Thread.sleep(150);
        assertTrue(timeoutSession.isTerminated());
        assertEquals("timeout", timeoutSession.getVariable("outcome"));

        // Case 2: Cancel timer via user.ack
        StateMachineSession ackSession = new StateMachineSession(parser.parse(scxml));
        ackSession.processEvent(new Event("user.ack"));
        assertTrue(ackSession.isTerminated());
        assertEquals("ok", ackSession.getVariable("outcome"));
    }
}
