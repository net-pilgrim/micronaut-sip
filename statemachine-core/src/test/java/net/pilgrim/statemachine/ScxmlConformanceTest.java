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
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
        CountDownLatch terminatedLatch = new CountDownLatch(1);
        AtomicBoolean callbackOnVirtualThread = new AtomicBoolean(false);
        StateMachineSession timeoutSession = new StateMachineSession("scxml-delay-1", parser.parse(scxml), false);
        timeoutSession.addListener(new StateMachineListener() {
            @Override
            public void onTerminated() {
                callbackOnVirtualThread.set(Thread.currentThread().isVirtual());
                terminatedLatch.countDown();
            }
        });
        timeoutSession.start();
        assertEquals("waiting", timeoutSession.getCurrentState());
        assertTrue(terminatedLatch.await(2, TimeUnit.SECONDS), "Delayed event should fire and terminate session");
        assertTrue(timeoutSession.isTerminated());
        assertTrue(callbackOnVirtualThread.get(), "Delayed event should dispatch on a virtual thread");
        assertEquals(0, timeoutSession.getScheduledTaskCount(), "Completed scheduled task must be removed");
        assertEquals("timeout", timeoutSession.getVariable("outcome"));

        // Case 2: Cancel timer via user.ack
        StateMachineSession ackSession = new StateMachineSession(parser.parse(scxml));
        ackSession.processEvent(new Event("user.ack"));
        assertTrue(ackSession.isTerminated());
        assertEquals(0, ackSession.getScheduledTaskCount());
        assertEquals("ok", ackSession.getVariable("outcome"));
    }

    @Test
    void testScxmlUnderscoreEventBindingAndInPredicateAcrossActions() {
        String scxml = """
                <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" initial="idle">
                  <datamodel>
                    <data id="capturedName" expr="''"/>
                    <data id="capturedCode" expr="0"/>
                    <data id="branchTaken" expr="''"/>
                    <data id="inIdleDuringCond" expr="false"/>
                    <data id="scriptResult" expr="''"/>
                  </datamodel>

                  <state id="idle">
                    <transition event="req.submit" cond="_event.data.code === 200 &amp;&amp; In('idle')" target="done">
                      <assign location="capturedName" expr="_event.name"/>
                      <assign location="capturedCode" expr="_event.data.code"/>
                      <if cond="_event.data.role === 'admin' &amp;&amp; In('idle')">
                        <assign location="branchTaken" expr="'admin'"/>
                      <else/>
                        <assign location="branchTaken" expr="'other'"/>
                      </if>
                      <script>
                        var eqCheck = (_event.data.code === 200) ? 'a=b' : 'no';
                        scriptResult = eqCheck || 'fallback';
                      </script>
                    </transition>
                  </state>

                  <final id="done">
                    <onentry>
                      <assign location="inIdleDuringCond" expr="In('done')"/>
                    </onentry>
                  </final>
                </scxml>
                """;

        StateMachineSession session = new StateMachineSession(parser.parse(scxml));

        // Wrong type ('200' string vs 200 int) must NOT match strict === guard
        assertFalse(session.processEvent(new Event("req.submit", "cli", Map.of("code", "200", "role", "admin"))));
        assertEquals("idle", session.getCurrentState());

        // Strict int 200 matches and binds _event in assign, if, and script
        assertTrue(session.processEvent(new Event("req.submit", "cli", Map.of("code", 200, "role", "admin"))));
        assertTrue(session.isTerminated());
        assertEquals("done", session.getCurrentState());
        assertEquals("req.submit", session.getVariable("capturedName"));
        assertEquals(200, session.getVariable("capturedCode"));
        assertEquals("admin", session.getVariable("branchTaken"));
        assertEquals("a=b", session.getVariable("scriptResult"));
        assertEquals(true, session.getVariable("inIdleDuringCond"));
    }

    @Test
    void testTargetlessTransitionAssigningStateVariableRunsExitAndEntry() {
        String scxml = """
                <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" initial="s1">
                  <datamodel>
                    <data id="trace" expr="''"/>
                    <data id="ticks" expr="0"/>
                  </datamodel>

                  <state id="s1">
                    <onentry>
                      <assign location="trace" expr="trace + 'EN:s1;'"/>
                    </onentry>
                    <onexit>
                      <assign location="trace" expr="trace + 'EX:s1;'"/>
                    </onexit>
                    <!-- Pure targetless internal transition (does not change current_state) -->
                    <transition event="tick">
                      <assign location="ticks" expr="ticks + 1"/>
                    </transition>
                    <!-- Targetless transition mutating current_state via assign -->
                    <transition event="advance">
                      <assign location="current_state" expr="'s2'"/>
                    </transition>
                  </state>

                  <final id="s2">
                    <onentry>
                      <assign location="trace" expr="trace + 'EN:s2;'"/>
                    </onentry>
                  </final>
                </scxml>
                """;

        List<String> entered = Collections.synchronizedList(new ArrayList<>());
        List<String> exited = Collections.synchronizedList(new ArrayList<>());
        List<String> changedEvents = Collections.synchronizedList(new ArrayList<>());

        StateMachineSession session = new StateMachineSession("targetless-1", parser.parse(scxml), false);
        session.addListener(new StateMachineListener() {
            @Override
            public void onStateEntered(String stateId, boolean finalState) {
                entered.add(stateId);
            }
            @Override
            public void onStateExited(String stateId) {
                exited.add(stateId);
            }
            @Override
            public void onStateChanged(String fromState, String toState, Event triggerEvent) {
                changedEvents.add(fromState + "->" + toState + ":" + (triggerEvent != null ? triggerEvent.getName() : "null"));
            }
        });
        session.start();

        // Internal tick must NOT exit or re-enter s1
        session.processEvent(new Event("tick"));
        assertEquals(1, session.getVariable("ticks"));
        assertEquals(List.of("s1"), entered);
        assertTrue(exited.isEmpty());

        // Targetless advance mutating current_state MUST exit s1, enter s2, and terminate on final
        session.processEvent(new Event("advance"));
        assertTrue(session.isTerminated());
        assertEquals("s2", session.getCurrentState());
        assertEquals(List.of("s1", "s2"), entered);
        assertEquals(List.of("s1"), exited);
        assertEquals(List.of("s1->s2:advance"), changedEvents);
        assertEquals("EN:s1;EX:s1;EN:s2;", session.getVariable("trace"));
    }

    @Test
    void testShortDelaySendDoesNotLeakScheduledTasks() throws Exception {
        String scxml = """
                <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" initial="burst">
                  <datamodel>
                    <data id="count" expr="0"/>
                  </datamodel>
                  <state id="burst">
                    <transition event="fire">
                      <send event="ping" delay="1ms"/>
                    </transition>
                    <transition event="ping">
                      <assign location="count" expr="count + 1"/>
                    </transition>
                  </state>
                </scxml>
                """;

        int total = 25;
        CountDownLatch allPings = new CountDownLatch(total);
        StateMachineSession session = new StateMachineSession(parser.parse(scxml));
        session.addListener(new StateMachineListener() {
            @Override
            public void onEventProcessed(Event event, boolean transitionMatched) {
                if ("ping".equals(event.getName())) {
                    allPings.countDown();
                }
            }
        });

        for (int i = 0; i < total; i++) {
            session.processEvent(new Event("fire"));
        }

        assertTrue(allPings.await(3, TimeUnit.SECONDS), "All short-delay pings should fire");
        assertEquals(total, session.getVariable("count"));
        assertEquals(0, session.getScheduledTaskCount(), "No completed tasks should remain in scheduledTasks");
        session.terminate();
    }

    @Test
    void testParserThreadSafetyUnderConcurrentParsing() throws Exception {
        String scxml = """
                <scxml xmlns="http://www.w3.org/2005/07/scxml" version="1.0" initial="s0">
                  <state id="s0">
                    <transition event="go" target="s1"/>
                  </state>
                  <final id="s1"/>
                </scxml>
                """;

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<StateMachineDefinition>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                futures.add(pool.submit(() -> parser.parse(scxml)));
            }
            for (Future<StateMachineDefinition> f : futures) {
                StateMachineDefinition def = f.get(5, TimeUnit.SECONDS);
                assertEquals("s0", def.initialState());
                assertEquals(2, def.states().size());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
