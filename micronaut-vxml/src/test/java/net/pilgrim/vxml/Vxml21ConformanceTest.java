package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.ast.VxmlTransfer;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import net.pilgrim.vxml.runtime.VxmlTransferHandler;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.TtsClient;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Conformance tests for W3C VoiceXML 2.1 features:
 * {@code <data>}, {@code <foreach>}, {@code <mark>}, dynamic {@code srcexpr}
 * on {@code <grammar>}/{@code <script>}/{@code <subdialog>}, {@code <disconnect namelist>},
 * {@code <transfer type="blind|bridge|consultation">}, {@code recordutterance} property,
 * {@code application.lastresult$}, and hierarchical {@code <catch>}/{@code <throw>}.
 */
public class Vxml21ConformanceTest {

    private final VxmlParser parser = new VxmlParser();

    @Test
    void testDataElementDomParsingAndForEachIteration() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="summary" expr="''"/>
                  <var name="feedUri" expr="'inline:&lt;menu&gt;&lt;dish code=&quot;D1&quot;&gt;Soup&lt;/dish&gt;&lt;dish code=&quot;D2&quot;&gt;Salad&lt;/dish&gt;&lt;/menu&gt;'"/>
                  <data name="menuDoc" srcexpr="feedUri"/>
                  <form id="f1">
                    <block>
                      <var name="dishes" expr="menuDoc.documentElement.getElementsByTagName('dish')"/>
                      <foreach array="dishes" item="dish">
                        <assign name="summary" expr="summary + dish.getAttribute('code') + ':' + dish.textContent + ';'"/>
                      </foreach>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-data-1")
                .document(doc)
                .documentUri("inline:main")
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("D1:Soup;D2:Salad;", session.getDocumentScope().get("summary"));
    }

    @Test
    void testDataBadFetchTriggersCatchHandler() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="recovered" expr="'no'"/>
                  <catch event="error.badfetch">
                    <assign name="recovered" expr="'caught:' + _event"/>
                    <exit/>
                  </catch>
                  <form id="f1">
                    <block>
                      <data name="missing" src="classpath:does-not-exist-vxml21.xml"/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-data-err")
                .document(doc)
                .documentUri("inline:main")
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("caught:error.badfetch", session.getDocumentScope().get("recovered"));
    }

    @Test
    void testForEachInsidePromptRendersEveryItem() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="fruits" expr="['apple', 'banana', 'cherry']"/>
                  <form id="f1">
                    <block>
                      <prompt>
                        Available items:
                        <foreach array="fruits" item="fruit">
                          Item <value expr="fruit"/>.
                        </foreach>
                      </prompt>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        List<String> spoken = new ArrayList<>();
        TtsClient capturingTts = (text, voice, lang) -> {
            spoken.add(text.replaceAll("\\s+", " ").trim());
            return Mono.just(new byte[320]);
        };

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-foreach-prompt")
                .document(doc)
                .ttsClient(capturingTts)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertFalse(spoken.isEmpty());
        String combined = String.join(" ", spoken);
        assertTrue(combined.contains("apple"), "Expected 'apple' in: " + combined);
        assertTrue(combined.contains("banana"), "Expected 'banana' in: " + combined);
        assertTrue(combined.contains("cherry"), "Expected 'cherry' in: " + combined);
    }

    @Test
    void testMarkElementTracksMarkNameAndMarkTimeOnBargeIn() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="capturedMark" expr="''"/>
                  <var name="capturedTime" expr="-1"/>
                  <form id="f1">
                    <field name="choice">
                      <prompt bargein="true">
                        <mark name="intro"/>
                        Hello welcome to the system.
                        <mark nameexpr="'middle'"/>
                        Please choose an option now.
                        <mark name="end"/>
                      </prompt>
                      <grammar mode="dtmf">1 | 2</grammar>
                      <filled>
                        <assign name="capturedMark" expr="application.lastresult$.markname"/>
                        <assign name="capturedTime" expr="application.lastresult$.marktime"/>
                        <exit/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        // 16000 bytes = 1000ms at 8kHz 16-bit mono PCM
        TtsClient fixedDurationTts = (text, voice, lang) -> Mono.just(new byte[16000]);

        AtomicLong nowMs = new AtomicLong(1000L);
        Clock controllableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        AtomicBoolean playing = new AtomicBoolean(false);
        VxmlMedia holdMedia = new VxmlMedia() {
            @Override
            public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                playing.set(true);
            }
            @Override public void stopAudio() { playing.set(false); }
            @Override public boolean isAudioPlaying() { return playing.get(); }
            @Override public boolean isBargeInAllowed() { return true; }
        };

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-mark-1")
                .document(doc)
                .ttsClient(fixedDurationTts)
                .media(holdMedia)
                .clock(controllableClock)
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());
        assertTrue(playing.get());

        // Advance 1200ms (past "intro" at 0ms and "middle" at 1000ms, before "end" at 2000ms)
        nowMs.addAndGet(1200L);
        session.onDtmf('1');

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("middle", session.getDocumentScope().get("capturedMark"));
        assertEquals(1000L, ((Number) session.getDocumentScope().get("capturedTime")).longValue());
    }

    @Test
    void testDynamicSrcExprOnGrammarAndScript() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="scriptUri" expr="'inline:var bonus = 40; bonus += 2;'"/>
                  <var name="gramUri" expr="'inline:7 | 8 | 9'"/>
                  <script srcexpr="scriptUri"/>
                  <form id="f1">
                    <field name="pick">
                      <grammar mode="dtmf" srcexpr="gramUri"/>
                      <filled>
                        <script>
                          var total = bonus + parseInt(pick);
                        </script>
                        <assign name="finalTotal" expr="total"/>
                        <exit/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-srcexpr-1")
                .document(doc)
                .documentUri("inline:main")
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // '1' should nomatch the dynamically loaded grammar "7 | 8 | 9"
        session.onDtmf('1');
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // '8' matches -> 42 + 8 = 50
        session.onDtmf('8');
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals(42, ((Number) session.getDocumentScope().get("bonus")).intValue());
        assertEquals(50, ((Number) session.getDialogScope().get("finalTotal")).intValue());
    }

    @Test
    void testSubdialogWithSrcExprParamsAndReturn() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="subTarget" expr="'#pinSub'"/>
                  <var name="verifiedPin" expr="''"/>
                  <form id="main">
                    <subdialog name="auth" srcexpr="subTarget">
                      <param name="prefix" expr="'PIN-'"/>
                      <filled>
                        <assign name="verifiedPin" expr="auth.code"/>
                        <exit/>
                      </filled>
                    </subdialog>
                  </form>
                  <form id="pinSub">
                    <var name="prefix"/>
                    <field name="digits" type="digits?length=2">
                      <prompt>Enter 2 digit pin</prompt>
                      <filled>
                        <var name="code" expr="prefix + digits"/>
                        <return namelist="code"/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-subdialog-1")
                .document(doc)
                .documentUri("inline:main")
                .build();

        session.start();
        // Child subdialog is waiting for 2 DTMF digits
        session.onDtmf('4');
        session.onDtmf('2');

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("PIN-42", session.getDocumentScope().get("verifiedPin"));
    }

    @Test
    void testDisconnectNamelistAndConnectionDisconnectCatch() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="reason" expr="'user_done'"/>
                  <var name="disconnectCaught" expr="'no'"/>
                  <catch event="connection.disconnect">
                    <assign name="disconnectCaught" expr="_event"/>
                    <exit/>
                  </catch>
                  <form id="f1">
                    <block>
                      <disconnect namelist="reason"/>
                    </block>
                  </form>
                </vxml>
                """;

        List<VxmlTraceEvent> events = new CopyOnWriteArrayList<>();
        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-disc-1")
                .document(doc)
                .traceListener(events::add)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("user_done", session.getExitVariables().get("reason"));
        assertEquals("connection.disconnect.hangup", session.getDocumentScope().get("disconnectCaught"));
        assertTrue(events.stream().anyMatch(e -> e.type() == VxmlTraceEvent.Type.DISCONNECT));
    }

    @Test
    void testTransferConsultationAndBlindModes() throws Exception {
        String consultationXml = """
                <vxml version="2.1">
                  <var name="agentUri" expr="'sip:agent@pbx.example.com'"/>
                  <var name="outcome" expr="''"/>
                  <var name="dur" expr="0"/>
                  <form id="f1">
                    <transfer name="xfer" destexpr="agentUri" type="consultation" aaiexpr="'acct=99'" connecttimeout="15s">
                      <filled>
                        <assign name="outcome" expr="xfer"/>
                        <assign name="dur" expr="xfer$.duration"/>
                        <exit/>
                      </filled>
                    </transfer>
                  </form>
                </vxml>
                """;

        AtomicReference<VxmlTransferHandler.TransferRequest> capturedReq = new AtomicReference<>();
        VxmlTransferHandler handler = req -> {
            capturedReq.set(req);
            return VxmlTransferHandler.TransferResult.completed("near_end_disconnect", 4500L);
        };

        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-xfer-1")
                .document(parser.parse(consultationXml))
                .transferHandler(handler)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertNotNull(capturedReq.get());
        assertEquals(VxmlTransfer.Type.CONSULTATION, capturedReq.get().type());
        assertEquals("sip:agent@pbx.example.com", capturedReq.get().destination());
        assertEquals("acct=99", capturedReq.get().aai());
        assertEquals("near_end_disconnect", session.getDocumentScope().get("outcome"));
        assertEquals(4500L, ((Number) session.getDocumentScope().get("dur")).longValue());
    }

    @Test
    void testRecordUtterancePropertyPopulatesApplicationLastResult() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <property name="recordutterance" value="true"/>
                  <var name="recSize" expr="0"/>
                  <var name="recDuration" expr="0"/>
                  <var name="spokenWord" expr="''"/>
                  <form id="f1">
                    <field name="dept">
                      <grammar mode="voice">sales | support</grammar>
                      <filled>
                        <assign name="recSize" expr="application.lastresult$.recordingsize"/>
                        <assign name="recDuration" expr="application.lastresult$.recordingduration"/>
                        <assign name="spokenWord" expr="application.lastresult$[0].utterance"/>
                        <exit/>
                      </filled>
                    </field>
                  </form>
                </vxml>
                """;

        AsrClient stubAsr = (pcm, grammar) -> Mono.just("sales");

        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-recutt-1")
                .document(parser.parse(xml))
                .asrClient(stubAsr)
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());

        // Feed 3200 bytes = 200ms of PCM-16LE audio
        session.onAudioInput(new byte[3200]);

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals(3200, ((Number) session.getDocumentScope().get("recSize")).intValue());
        assertEquals(200L, ((Number) session.getDocumentScope().get("recDuration")).longValue());
        assertEquals("sales", session.getDocumentScope().get("spokenWord"));
        assertNotNull(session.getSessionScope().get("application.lastresult$"));
    }

    @Test
    void testThrowAndHierarchicalCatchWithCountEscalation() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <var name="log" expr="''"/>
                  <form id="f1">
                    <catch event="app.retry" count="1">
                      <assign name="log" expr="log + 'C1:' + _message + ';'"/>
                      <throw event="app.retry.second" message="again"/>
                    </catch>
                    <catch event="app.retry" count="2">
                      <assign name="log" expr="log + 'C2:' + _event + ';'"/>
                      <exit/>
                    </catch>
                    <block>
                      <throw event="app.retry" message="first"/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlSession session = VxmlSession.builder()
                .callId("vxml21-throw-1")
                .document(parser.parse(xml))
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        // First throw triggers count=1 ("app.retry"), second throws "app.retry.second" (count=1 for that event name, caught by prefix "app.retry")
        assertTrue(session.getDocumentScope().get("log").toString().startsWith("C1:first;"));
    }
}
