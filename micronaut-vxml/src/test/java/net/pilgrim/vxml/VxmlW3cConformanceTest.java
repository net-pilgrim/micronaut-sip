package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class VxmlW3cConformanceTest {

    private final VxmlParser parser = new VxmlParser();

    @Test
    void testFiaFormItemsOrderAndConditionals() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="path" expr="''"/>
                  <form id="f1">
                    <block>
                      <assign name="path" expr="path + 'B1;'"/>
                    </block>
                    <block cond="false">
                      <assign name="path" expr="path + 'SKIPPED;'"/>
                    </block>
                    <block cond="true">
                      <assign name="path" expr="path + 'B2;'"/>
                    </block>
                    <field name="fld">
                      <prompt>Enter digit</prompt>
                      <filled>
                        <assign name="path" expr="path + 'FLD:' + fld + ';'"/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        AtomicBoolean completed = new AtomicBoolean(false);
        VxmlSession session = VxmlSession.builder()
                .callId("w3c-fia-1")
                .document(doc)
                .documentUri("inline:f1")
                .onDialogComplete(() -> completed.set(true))
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        session.onDtmf('5');

        assertTrue(completed.get());
        assertEquals("B1;B2;FLD:5;", session.getDocumentScope().get("path"));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void testClearResetAndRevisit() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="visits" expr="0"/>
                  <form id="f1">
                    <field name="pin" type="digits?length=2">
                      <prompt>Enter pin</prompt>
                      <filled>
                        <assign name="visits" expr="visits + 1"/>
                        <if cond="visits == 1">
                          <clear namelist="pin"/>
                        <else/>
                          <exit/>
                        </if>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        AtomicBoolean completed = new AtomicBoolean(false);
        VxmlSession session = VxmlSession.builder()
                .callId("w3c-clear-1")
                .document(doc)
                .documentUri("inline:f1")
                .onDialogComplete(() -> completed.set(true))
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // First entry
        session.onDtmf('1');
        session.onDtmf('2');

        // Should have cleared pin and revisited, waiting for input again
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());
        assertEquals(1.0, ((Number) session.getDocumentScope().get("visits")).doubleValue(), 0.01);

        // Second entry
        session.onDtmf('3');
        session.onDtmf('4');

        assertTrue(completed.get());
        assertEquals(2.0, ((Number) session.getDocumentScope().get("visits")).doubleValue(), 0.01);
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void testVariablesScopingAndExpressionInterpolation() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="globalCount" expr="10"/>
                  <form id="first">
                    <block>
                      <assign name="globalCount" expr="globalCount + 5"/>
                      <goto next="#second"/>
                    </block>
                  </form>
                  <form id="second">
                    <block>
                      <assign name="globalCount" expr="globalCount * 2"/>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        AtomicBoolean completed = new AtomicBoolean(false);
        VxmlSession session = VxmlSession.builder()
                .callId("w3c-scope-1")
                .document(doc)
                .documentUri("inline:first")
                .onDialogComplete(() -> completed.set(true))
                .build();

        session.start();

        assertTrue(completed.get());
        // (10 + 5) * 2 = 30
        assertEquals(30.0, ((Number) session.getDocumentScope().get("globalCount")).doubleValue(), 0.01);
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void testControlFlowIfElseIfElseAndGotoNextItem() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="res" expr="''"/>
                  <form id="f">
                    <block name="step1">
                      <assign name="res" expr="res + 'STEP1;'"/>
                      <goto nextitem="step2"/>
                    </block>
                    <block name="skipped">
                      <assign name="res" expr="res + 'SKIPPED;'"/>
                    </block>
                    <block name="step2">
                      <assign name="res" expr="res + 'STEP2;'"/>
                      <if cond="false">
                        <assign name="res" expr="res + 'IF;'"/>
                      <elseif cond="true"/>
                        <assign name="res" expr="res + 'ELSEIF;'"/>
                      <else/>
                        <assign name="res" expr="res + 'ELSE;'"/>
                      </if>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        AtomicBoolean completed = new AtomicBoolean(false);
        VxmlSession session = VxmlSession.builder()
                .callId("w3c-control-1")
                .document(doc)
                .documentUri("inline:f")
                .onDialogComplete(() -> completed.set(true))
                .build();

        session.start();

        assertTrue(completed.get());
        assertEquals("STEP1;STEP2;ELSEIF;", session.getDocumentScope().get("res"));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void testEventsNoMatchNoInputReprompt() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="events" expr="''"/>
                  <form id="f">
                    <field name="choice">
                      <grammar mode="dtmf" root="r">
                        <rule id="r">
                          <one-of>
                            <item>1</item>
                            <item>2</item>
                          </one-of>
                        </rule>
                      </grammar>
                      <prompt>Choose 1 or 2</prompt>
                      <nomatch>
                        <assign name="events" expr="events + 'NOMATCH;'"/>
                        <reprompt/>
                      </nomatch>
                      <noinput>
                        <assign name="events" expr="events + 'NOINPUT;'"/>
                        <reprompt/>
                      </noinput>
                      <filled>
                        <assign name="events" expr="events + 'FILLED;'"/>
                        <exit/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        AtomicBoolean completed = new AtomicBoolean(false);
        VxmlSession session = VxmlSession.builder()
                .callId("w3c-events-1")
                .document(doc)
                .documentUri("inline:f")
                .onDialogComplete(() -> completed.set(true))
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // Trigger nomatch with '9'
        session.onDtmf('9');
        assertEquals("NOMATCH;", session.getDocumentScope().get("events"));
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // Now enter valid '1'
        session.onDtmf('1');
        assertTrue(completed.get());
        assertEquals("NOMATCH;FILLED;", session.getDocumentScope().get("events"));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }
}
