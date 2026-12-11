package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.ast.VxmlModule;
import net.pilgrim.vxml.ast.VxmlProfile;
import net.pilgrim.vxml.ast.VxmlSpeaker;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import net.pilgrim.vxml.speech.SpeakerVerificationClient;
import net.pilgrim.vxml.speech.TtsClient;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Conformance tests for W3C VoiceXML 3.0 (<a href="https://www.w3.org/TR/voicexml30/">TR/voicexml30</a>)
 * modular features: Profiles, External Grammar Module, Builtin SSML Module, Media Module,
 * Parseq Module ({@code <par>}/{@code <seq>}), Speaker Verification (SIV), and DFP State Flow.
 */
public class Vxml30ConformanceTest {

    private final VxmlParser parser = new VxmlParser();

    @Test
    void testVoiceXml30RootNamespaceAndProfiles() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0" profile="maximal">
                  <dialog id="d1">
                    <block>
                      <exit/>
                    </block>
                  </dialog>
                </voicexml>
                """;

        VxmlDocument doc = parser.parse(xml);
        assertTrue(doc.isVoiceXml30());
        assertEquals("3.0", doc.getVersion());
        assertEquals("http://www.w3.org/TR/voicexml30/", doc.getXmlns());
        assertEquals(VxmlProfile.MAXIMAL, doc.getProfile());
        assertTrue(doc.getProfile().supports(VxmlModule.PARSEQ));
        assertTrue(doc.getProfile().supports(VxmlModule.MEDIA));
        assertTrue(doc.getProfile().supports(VxmlModule.SPEAKER_VERIFICATION));
        assertTrue(doc.getProfile().supports(VxmlModule.STATE_FLOW));
        assertFalse(VxmlProfile.LEGACY.supports(VxmlModule.STATE_FLOW));
        assertTrue(VxmlProfile.BASIC.supports(VxmlModule.MEDIA));
    }

    @Test
    void testExternalGrammarModuleAndGrammarWeightPriority() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0">
                  <var name="extGram" expr="'inline:&lt;grammar root=&quot;r&quot;&gt;&lt;rule id=&quot;r&quot;&gt;&lt;one-of&gt;&lt;item&gt;1&lt;tag&gt;HIGH_PRIORITY&lt;/tag&gt;&lt;/item&gt;&lt;/one-of&gt;&lt;/rule&gt;&lt;/grammar&gt;'"/>
                  <var name="picked" expr="''"/>
                  <form id="f1">
                    <field name="opt">
                      <grammar mode="dtmf" weight="0.2">
                        <rule id="low"><one-of><item>1<tag>LOW_PRIORITY</tag></item></one-of></rule>
                      </grammar>
                      <grammar mode="dtmf" weight="0.9">
                        <externalgrammar srcexpr="extGram" type="application/srgs+xml"/>
                      </grammar>
                      <filled>
                        <assign name="picked" expr="opt"/>
                        <exit/>
                      </filled>
                    </field>
                  </form>
                </voicexml>
                """;

        VxmlDocument doc = parser.parse(xml);
        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-extgram-1")
                .document(doc)
                .build();

        session.start();
        assertEquals(VxmlSession.State.WAITING_FOR_INPUT, session.getState());
        session.onDtmf('1');

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("HIGH_PRIORITY", session.getDocumentScope().get("picked"));
    }

    @Test
    void testBuiltinSsmlModuleSpeakBreakSayAsAndSub() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0">
                  <form id="f1">
                    <block>
                      <prompt>
                        <speak>
                          Welcome to <sub alias="VoiceXML Three">VXML3</sub>
                          <break time="100ms"/>
                          Code <say-as interpret-as="digits">429</say-as>
                        </speak>
                      </prompt>
                      <exit/>
                    </block>
                  </form>
                </voicexml>
                """;

        List<String> ttsTexts = new ArrayList<>();
        TtsClient tts = (text, voice, lang) -> {
            ttsTexts.add(text.replaceAll("\\s+", " ").trim());
            return Mono.just(createConstantPcm(100, (short) 500));
        };

        AtomicReference<byte[]> played = new AtomicReference<>();
        VxmlMedia captureMedia = new VxmlMedia() {
            @Override public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                played.set(pcmAudio);
                if (onFinished != null) onFinished.run();
            }
            @Override public void stopAudio() {}
            @Override public boolean isAudioPlaying() { return false; }
            @Override public boolean isBargeInAllowed() { return true; }
        };

        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-ssml-1")
                .document(parser.parse(xml))
                .ttsClient(tts)
                .media(captureMedia)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals(2, ttsTexts.size());
        assertTrue(ttsTexts.get(0).contains("VoiceXML Three"));
        assertTrue(ttsTexts.get(1).contains("4 2 9"));

        // 200 bytes (100 samples) + 1600 bytes silence (100ms @ 16B/ms) + 200 bytes = 2000 bytes
        assertNotNull(played.get());
        assertEquals(2000, played.get().length);
    }

    @Test
    void testMediaModuleClipGainRepeatAndFallback() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0">
                  <var name="clipUri" expr="'mem://tone.pcm'"/>
                  <form id="f1">
                    <block>
                      <prompt>
                        <media srcexpr="clipUri" clipBegin="10ms" clipEnd="30ms" repeatCount="2" soundLevel="-6dB"/>
                        <media src="mem://missing.pcm">Fallback text spoken</media>
                      </prompt>
                      <exit/>
                    </block>
                  </form>
                </voicexml>
                """;

        // 50ms of constant PCM sample 1000 => 50 * 8 = 400 samples (800 bytes)
        byte[] sourcePcm = createConstantPcm(400, (short) 1000);
        VxmlAudioLoader loader = uri -> {
            if ("mem://tone.pcm".equals(uri)) return sourcePcm;
            throw new java.io.FileNotFoundException(uri);
        };

        List<String> ttsTexts = new ArrayList<>();
        TtsClient tts = (text, voice, lang) -> {
            ttsTexts.add(text.trim());
            return Mono.just(createConstantPcm(10, (short) 100));
        };

        AtomicReference<byte[]> played = new AtomicReference<>();
        VxmlMedia captureMedia = new VxmlMedia() {
            @Override public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                played.set(pcmAudio);
                if (onFinished != null) onFinished.run();
            }
            @Override public void stopAudio() {}
            @Override public boolean isAudioPlaying() { return false; }
            @Override public boolean isBargeInAllowed() { return true; }
        };

        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-media-1")
                .document(parser.parse(xml))
                .audioLoader(loader)
                .ttsClient(tts)
                .media(captureMedia)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals(List.of("Fallback text spoken"), ttsTexts);

        // Clipped 20ms (320 bytes) * repeatCount 2 = 640 bytes + 20 bytes fallback TTS = 660 bytes
        byte[] out = played.get();
        assertNotNull(out);
        assertEquals(660, out.length);

        // Verify -6dB (~0.501x) attenuation applied to first sample (1000 -> ~501)
        short firstSample = ByteBuffer.wrap(out, 0, 2).order(ByteOrder.LITTLE_ENDIAN).getShort();
        assertTrue(firstSample >= 495 && firstSample <= 510, "Expected ~501 after -6dB, got " + firstSample);
    }

    @Test
    void testParseqModuleParallelPcmMixingAndConcurrentVideo() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0">
                  <form id="f1">
                    <block>
                      <prompt>
                        <seq>
                          <par>
                            <media src="mem://music.pcm"/>
                            <media src="mem://voice.pcm"/>
                            <media src="mem://banner.mp4" type="video/mp4"/>
                          </par>
                          <media src="mem://chime.pcm"/>
                        </seq>
                      </prompt>
                      <exit/>
                    </block>
                  </form>
                </voicexml>
                """;

        Map<String, byte[]> assets = Map.of(
                "mem://music.pcm", createConstantPcm(100, (short) 300),  // 200 bytes
                "mem://voice.pcm", createConstantPcm(150, (short) 400),  // 300 bytes
                "mem://chime.pcm", createConstantPcm(50, (short) 200),   // 100 bytes
                "mem://banner.mp4", new byte[]{1, 2, 3, 4}
        );
        VxmlAudioLoader loader = uri -> assets.get(uri);

        AtomicReference<byte[]> played = new AtomicReference<>();
        AtomicReference<String> videoMime = new AtomicReference<>();
        VxmlMedia captureMedia = new VxmlMedia() {
            @Override public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                played.set(pcmAudio);
                if (onFinished != null) onFinished.run();
            }
            @Override public void showVideo(byte[] imageData, String mimeType) {
                videoMime.set(mimeType);
            }
            @Override public void stopAudio() {}
            @Override public boolean isAudioPlaying() { return false; }
            @Override public boolean isBargeInAllowed() { return true; }
        };

        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-parseq-1")
                .document(parser.parse(xml))
                .audioLoader(loader)
                .media(captureMedia)
                .build();

        session.start();
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("video/mp4", videoMime.get());

        // <par> length = max(200, 300) = 300 bytes, followed sequentially by <media chime> = 100 bytes => 400 bytes total
        byte[] out = played.get();
        assertNotNull(out);
        assertEquals(400, out.length);

        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        // Sample 0: mixed 300 + 400 = 700
        assertEquals(700, bb.getShort(0));
        // Sample 120 (byte 240): only voice track active -> 400
        assertEquals(400, bb.getShort(240));
        // Sample 160 (byte 320): chime track in <seq> -> 200
        assertEquals(200, bb.getShort(320));
    }

    @Test
    void testSpeakerVerificationModuleSiv() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0">
                  <var name="userId" expr="'alice@example.com'"/>
                  <var name="verified" expr="''"/>
                  <var name="conf" expr="0"/>
                  <form id="f1">
                    <speaker name="voiceprint" mode="verify" claimantexpr="userId" threshold="0.8" maxtime="5s">
                      <filled>
                        <assign name="verified" expr="voiceprint"/>
                        <assign name="conf" expr="voiceprint$.score"/>
                        <exit/>
                      </filled>
                    </speaker>
                  </form>
                </voicexml>
                """;

        SpeakerVerificationClient sivClient = (pcm, mode, claimant, threshold) -> {
            assertEquals(VxmlSpeaker.Mode.VERIFY, mode);
            assertEquals("alice@example.com", claimant);
            assertTrue(pcm.length > 0);
            return Mono.just(SpeakerVerificationClient.SpeakerVerificationResult.accepted(claimant, 0.94));
        };

        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-siv-1")
                .document(parser.parse(xml))
                .speakerVerificationClient(sivClient)
                .build();

        session.start();
        assertEquals(VxmlSession.State.VERIFYING_SPEAKER, session.getState());

        session.onAudioInput(createConstantPcm(160, (short) 500));
        session.onSpeakerCaptureComplete();

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("accepted", session.getDocumentScope().get("verified"));
        assertEquals(0.94, ((Number) session.getDocumentScope().get("conf")).doubleValue(), 0.001);
    }

    @Test
    void testDfpStateFlowEngineWithTransitionsAndOnEntryOnExit() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0" initial="welcome">
                  <var name="trace" expr="''"/>
                  <state id="welcome">
                    <onentry>
                      <assign name="trace" expr="trace + 'ENTER:welcome;'"/>
                    </onentry>
                    <onexit>
                      <assign name="trace" expr="trace + 'EXIT:welcome;'"/>
                    </onexit>
                    <transition event="dtmf.1" target="confirm">
                      <assign name="trace" expr="trace + 'TR:1;'"/>
                    </transition>
                  </state>
                  <state id="confirm">
                    <onentry>
                      <assign name="trace" expr="trace + 'ENTER:confirm;'"/>
                    </onentry>
                    <transition event="speech.match" cond="_eventData == 'yes'" target="done">
                      <assign name="trace" expr="trace + 'TR:yes;'"/>
                    </transition>
                  </state>
                  <final id="done">
                    <onentry>
                      <assign name="trace" expr="trace + 'FINAL:done;'"/>
                    </onentry>
                  </final>
                </voicexml>
                """;

        List<VxmlTraceEvent> events = new CopyOnWriteArrayList<>();
        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-flow-1")
                .document(parser.parse(xml))
                .traceListener(events::add)
                .build();

        session.start();
        assertNotNull(session.getFlowStateMachine(), "VoiceXML 3.0 DFP flow should be backed by :statemachine-core StateMachineSession");
        assertEquals(VxmlSession.State.WAITING_FOR_EVENT, session.getState());
        assertEquals("welcome", session.getCurrentFlowState().getId());
        assertEquals("welcome", session.getFlowStateMachine().getCurrentState());

        // Trigger dtmf.1 -> transitions to confirm
        session.onDtmf('1');
        assertEquals(VxmlSession.State.WAITING_FOR_EVENT, session.getState());
        assertEquals("confirm", session.getCurrentFlowState().getId());

        // Non-matching cond ('no') should stay in confirm
        session.onSpeech("no");
        assertEquals("confirm", session.getCurrentFlowState().getId());

        // Matching speech ('yes') -> transitions to <final id="done"> and terminates
        session.onSpeech("yes");
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("ENTER:welcome;EXIT:welcome;TR:1;ENTER:confirm;TR:yes;FINAL:done;",
                session.getDocumentScope().get("trace"));
        assertTrue(events.stream().anyMatch(e -> e.type() == VxmlTraceEvent.Type.STATE_TRANSITION));
    }

    @Test
    void testDfpStateFlowDelayedSendRaiseAndEventlessTransitionViaStateMachineCore() throws Exception {
        String xml = """
                <voicexml xmlns="http://www.w3.org/TR/voicexml30/" version="3.0" initial="init">
                  <var name="steps" expr="''"/>
                  <state id="init">
                    <onentry>
                      <assign name="steps" expr="steps + 'INIT;'"/>
                      <raise event="go.wait"/>
                    </onentry>
                    <transition event="go.wait" target="wait_timer"/>
                  </state>
                  <state id="wait_timer">
                    <onentry>
                      <assign name="steps" expr="steps + 'WAIT;'"/>
                      <send event="timer.expired" delay="50ms" sendid="t1"/>
                    </onentry>
                    <transition event="timer.expired" target="auto_check"/>
                  </state>
                  <state id="auto_check">
                    <onentry>
                      <assign name="steps" expr="steps + 'AUTO;'"/>
                    </onentry>
                    <transition cond="true" target="finished"/>
                  </state>
                  <final id="finished">
                    <onentry>
                      <assign name="steps" expr="steps + 'DONE;'"/>
                    </onentry>
                  </final>
                </voicexml>
                """;

        VxmlSession session = VxmlSession.builder()
                .callId("vxml30-sm-timer-1")
                .document(parser.parse(xml))
                .build();

        session.start();
        assertNotNull(session.getFlowStateMachine());
        assertEquals("wait_timer", session.getCurrentFlowState().getId());

        // Wait for StateMachineSession virtual-thread timer to fire timer.expired -> auto_check -> finished
        long deadline = System.currentTimeMillis() + 1000;
        while (session.getState() != VxmlSession.State.TERMINATED && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }

        assertEquals(VxmlSession.State.TERMINATED, session.getState());
        assertEquals("INIT;WAIT;AUTO;DONE;", session.getDocumentScope().get("steps"));
    }

    private static byte[] createConstantPcm(int samples, short amplitude) {
        ByteBuffer buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) {
            buf.putShort(amplitude);
        }
        return buf.array();
    }
}
