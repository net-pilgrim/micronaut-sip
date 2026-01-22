package net.pilgrim.vxml.test;

import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import net.pilgrim.vxml.speech.ToneGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class VxmlPlaywrightTest {

    @Test
    void testBargeInCutsOffRenderedPromptAudio() {
        String xml = """
                <vxml version="2.1">
                  <var name="dest" expr="'none'"/>
                  <menu id="main">
                    <prompt bargein="true">Press 1 for Sales or 2 for Support right now</prompt>
                    <choice dtmf="1" next="#sales"/>
                    <choice dtmf="2" next="#support"/>
                  </menu>
                  <form id="sales">
                    <block>
                      <assign name="dest" expr="'sales'"/>
                      <exit/>
                    </block>
                  </form>
                  <form id="support">
                    <block>
                      <assign name="dest" expr="'support'"/>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlCall call = VxmlCall.fromXml(xml)
                .withCallId("bargein-cutoff")
                .dial()
                .expectState(VxmlSession.State.WAITING_FOR_INPUT)
                .bargeInDtmf('1', Duration.ofMillis(120))
                .expectAudioPlaying(false)
                .expectEvent(VxmlTraceEvent.Type.BARGE_IN, e -> Boolean.TRUE.equals(e.attributes().get("allowed")))
                .expectEvent(VxmlTraceEvent.Type.TRANSITION, e -> "#sales".equals(e.attributes().get("target")))
                .expectVariable("dest", "sales")
                .expectExit()
                .expectNoClipping();

        // Full default TTS prompt is ~1350 ms; barge-in at 120 ms must have cut off rendered PCM early
        VirtualVxmlMedia.AudioStats stats = call.media().computeIvrAudioStats();
        assertTrue(stats.durationMs() >= 120 && stats.durationMs() <= 160,
                "Expected barge-in cutoff around 120-140 ms, got " + stats.durationMs() + " ms");
    }

    @Test
    void testNonBargeablePromptIgnoresEarlyDtmfUntilPromptEnds() {
        String xml = """
                <vxml version="2.1">
                  <var name="dest" expr="'none'"/>
                  <menu id="main">
                    <prompt bargein="false">Please listen carefully before pressing one</prompt>
                    <choice dtmf="1" next="#done"/>
                  </menu>
                  <form id="done">
                    <block>
                      <assign name="dest" expr="'done'"/>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        VxmlCall.fromXml(xml)
                .withCallId("bargein-blocked")
                .dial()
                .advance(Duration.ofMillis(100))
                .expectAudioPlaying(true)
                .pressDtmf('1') // ignored because bargein="false"
                .expectAudioPlaying(true)
                .expectState(VxmlSession.State.WAITING_FOR_INPUT)
                .expectEvent(VxmlTraceEvent.Type.BARGE_IN, e -> Boolean.FALSE.equals(e.attributes().get("allowed")))
                .waitForPromptEnd(Duration.ofSeconds(5))
                .pressDtmf('1')
                .expectVariable("dest", "done")
                .expectExit();
    }

    @Test
    void testNoInputTimeoutWithoutWallClockSleep() {
        String xml = """
                <vxml version="2.1">
                  <var name="timedOut" expr="'no'"/>
                  <form id="f1">
                    <field name="pin" type="digits?length=4">
                      <prompt timeout="4s">Enter your four digit PIN</prompt>
                      <noinput>
                        <assign name="timedOut" expr="'yes'"/>
                        <exit/>
                      </noinput>
                    </field>
                  </form>
                </vxml>
                """;

        VxmlCall call = VxmlCall.fromXml(xml)
                .withCallId("noinput-virtual")
                .dial()
                .advance(Duration.ofSeconds(3))
                .expectState(VxmlSession.State.WAITING_FOR_INPUT)
                .advance(Duration.ofSeconds(1))
                .expectEvent(VxmlTraceEvent.Type.NO_INPUT, e -> "pin".equals(e.attributes().get("field")))
                .expectVariable("timedOut", "yes")
                .expectExit();

        assertEquals(Duration.ofSeconds(4), call.elapsed());
    }

    @Test
    void testCallerAudioInjectionForAsrAndRecord() {
        String xml = """
                <vxml version="2.1">
                  <form id="voiceFlow">
                    <field name="confirm">
                      <grammar mode="voice">yes | no</grammar>
                      <prompt>Say yes to leave a message</prompt>
                    </field>
                    <record name="voicemail" beep="false" maxtime="5s" dtmfterm="true">
                      <filled><exit/></filled>
                    </record>
                  </form>
                </vxml>
                """;

        byte[] callerVoice = ToneGenerator.generateTone(300, 200);

        VxmlCall call = VxmlCall.fromXml(xml)
                .withCallId("asr-and-record")
                .withAsr((pcm, grammar) -> Mono.just("yes"))
                .dial()
                .waitForPromptEnd(Duration.ofSeconds(3))
                .speakAudio(callerVoice)
                .expectState(VxmlSession.State.RECORDING)
                .advance(Duration.ofMillis(500))
                .speakAudio(callerVoice)
                .advance(Duration.ofMillis(500))
                .pressDtmf('#')
                .expectVariable("confirm", "yes")
                .expectVariable("voicemail$.duration", 1000L)
                .expectVariable("voicemail$.termchar", "#")
                .expectExit();

        byte[] recorded = (byte[]) call.session().getDialogScope().get("voicemail");
        assertArrayEquals(callerVoice, recorded);
    }

    @Test
    void testExportTraceBundleProducesValidWavJsonAndHtml(@TempDir Path tempDir) throws Exception {
        String xml = """
                <vxml version="2.1">
                  <menu id="main">
                    <prompt bargein="true">Welcome to Micronaut VoiceXML</prompt>
                    <choice dtmf="1" next="#bye"/>
                  </menu>
                  <form id="bye">
                    <block><exit/></block>
                  </form>
                </vxml>
                """;

        VxmlCall.fromXml(xml)
                .withCallId("trace-export-test")
                .dial()
                .waitForPromptEnd(Duration.ofSeconds(3))
                .pressDtmf('1')
                .expectExit()
                .expectNoClipping()
                .exportTrace(tempDir);

        Path wav = tempDir.resolve("call.wav");
        Path json = tempDir.resolve("trace.json");
        Path html = tempDir.resolve("trace.html");

        assertTrue(Files.exists(wav));
        assertTrue(Files.exists(json));
        assertTrue(Files.exists(html));

        byte[] wavBytes = Files.readAllBytes(wav);
        assertTrue(wavBytes.length > 44);
        assertEquals("RIFF", new String(wavBytes, 0, 4, StandardCharsets.US_ASCII));
        assertEquals("WAVE", new String(wavBytes, 8, 4, StandardCharsets.US_ASCII));

        String jsonText = Files.readString(json);
        assertTrue(jsonText.contains("\"callId\": \"trace-export-test\""));
        assertTrue(jsonText.contains("\"PROMPT_PLAY\""));
        assertTrue(jsonText.contains("\"SESSION_TERMINATED\""));

        String htmlText = Files.readString(html);
        assertTrue(htmlText.contains("data:audio/wav;base64,"));
        assertTrue(htmlText.contains("<canvas id=\"wave\""));
    }

    @Test
    void testPerceptualExpectHeardVerifiesRenderedPromptPcm() {
        String xml = """
                <vxml version="2.1">
                  <menu id="main">
                    <prompt bargein="true">Welcome to billing</prompt>
                    <choice dtmf="1" next="#balance"/>
                  </menu>
                  <form id="balance">
                    <block>
                      <prompt>Your balance is zero</prompt>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;

        // Deterministic TTS that encodes distinct frequencies per prompt so our verifier ASR can distinguish them
        VxmlCall.fromXml(xml)
                .withCallId("perceptual-asr")
                .withTts((text, voice, locale) -> {
                    int freq = text.contains("billing") ? 440 : 880;
                    return Mono.just(ToneGenerator.generateTone(freq, 200));
                })
                .withVerifierAsr((pcm, grammar) -> {
                    // Estimate zero-crossing rate on the rendered PCM to classify 440 Hz vs 880 Hz
                    int crossings = 0;
                    short prev = 0;
                    for (int i = 0; i + 1 < pcm.length; i += 2) {
                        short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                        if ((prev < 0 && s >= 0) || (prev >= 0 && s < 0)) crossings++;
                        prev = s;
                    }
                    double estHz = (crossings / 2.0) / ((pcm.length / 2.0) / 8000.0);
                    return Mono.just(estHz > 650 ? "Your balance is zero" : "Welcome to billing");
                })
                .dial()
                .waitForPromptEnd(Duration.ofSeconds(2))
                .expectHeard("welcome to billing")
                .pressDtmf('1')
                .waitForPromptEnd(Duration.ofSeconds(2))
                .expectHeard("balance is zero")
                .expectExit();
    }

    @Test
    void testWordOverlapHandlesWhitespacePunctuationAndDigits() {
        assertEquals(1.0, VxmlCall.wordOverlap("press 1 for sales", "Press\tone,\nfor   sales!"));
        assertEquals(0.5, VxmlCall.wordOverlap("hello world", "hello\tthere"));
    }
}
