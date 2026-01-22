package net.pilgrim.vxml.test.demo;

import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import net.pilgrim.vxml.speech.ToneGenerator;
import net.pilgrim.vxml.test.VirtualVxmlMedia;
import net.pilgrim.vxml.test.VxmlCall;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Duration;

/**
 * Self-contained runnable demo of Playwright-style VoiceXML testing.
 * <p>
 * Run via: {@code ./gradlew :micronaut-vxml-test:runDemo}
 */
public final class VxmlPlaywrightDemo {

    private static final String BANK_IVR_VXML = """
            <vxml version="2.1">
              <var name="department" expr="'none'"/>
              <menu id="main">
                <prompt bargein="true">Welcome to Pilgrim Bank. Press 1 for Support or 2 for Billing.</prompt>
                <choice dtmf="1" next="#support"/>
                <choice dtmf="2" next="#billing"/>
              </menu>

              <form id="support">
                <block>
                  <assign name="department" expr="'support'"/>
                </block>
                <field name="pin" type="digits?length=4">
                  <prompt bargein="false" timeout="5s">Please enter your four digit security PIN.</prompt>
                </field>
                <field name="confirm">
                  <grammar mode="voice">yes | no</grammar>
                  <prompt bargein="true">Say yes to leave a callback message.</prompt>
                </field>
                <record name="callbackMsg" beep="true" maxtime="5s" dtmfterm="true">
                  <prompt>Leave your message after the beep and press pound when finished.</prompt>
                  <filled>
                    <prompt>Thank you. Goodbye.</prompt>
                    <exit/>
                  </filled>
                </record>
              </form>

              <form id="billing">
                <block>
                  <assign name="department" expr="'billing'"/>
                  <exit/>
                </block>
              </form>
            </vxml>
            """;

    public static void main(String[] args) throws Exception {
        Path outputDir = args.length > 0
                ? Path.of(args[0])
                : Path.of("build/vxml-demo-trace");

        byte[] callerSpeech = ToneGenerator.generateTone(320, 260);
        byte[] voicemailAudio = ToneGenerator.generateTone(280, 600);

        VxmlCall call = VxmlCall.fromXml(BANK_IVR_VXML)
                .withCallId("pilgrim-bank-demo")
                .withTts((text, voice, locale) -> {
                    int freq = text.contains("Welcome") ? 440
                            : text.contains("PIN") ? 554
                            : text.contains("Say yes") ? 659
                            : 784;
                    int durMs = Math.min(1800, Math.max(400, text.split("\\s+").length * 140));
                    return Mono.just(ToneGenerator.generateTone(freq, durMs));
                })
                .withAsr((pcm, grammar) -> Mono.just("yes"))
                .withVerifierAsr((pcm, grammar) -> Mono.just("rendered audio ok (" + pcm.length + " bytes)"))
                .dial()
                // 1. Barge-in mid-prompt on main menu at 240 ms
                .expectState(VxmlSession.State.WAITING_FOR_INPUT)
                .bargeInDtmf('1', Duration.ofMillis(240))
                .expectEvent(VxmlTraceEvent.Type.BARGE_IN, e -> Boolean.TRUE.equals(e.attributes().get("allowed")))
                // 2. Non-bargeable PIN prompt: early digit '9' is ignored until prompt finishes
                .advance(Duration.ofMillis(120))
                .pressDtmf('9')
                .expectEvent(VxmlTraceEvent.Type.BARGE_IN, e -> Boolean.FALSE.equals(e.attributes().get("allowed")))
                .waitForPromptEnd(Duration.ofSeconds(5))
                .pressDtmf('1').pressDtmf('2').pressDtmf('3').pressDtmf('4')
                // 3. Voice confirmation via injected PCM audio
                .waitForPromptEnd(Duration.ofSeconds(5))
                .speakAudio(callerSpeech)
                // 4. Wait for record prompt + beep, leave 600 ms message, terminate with '#'
                .waitForState(VxmlSession.State.RECORDING, Duration.ofSeconds(5))
                .speakAudio(voicemailAudio)
                .advance(Duration.ofMillis(600))
                .pressDtmf('#')
                // 5. Wait for goodbye prompt, verify variables & audio health, export trace bundle
                .waitForState(VxmlSession.State.TERMINATED, Duration.ofSeconds(5))
                .expectVariable("department", "support")
                .expectVariable("pin", "1234")
                .expectVariable("confirm", "yes")
                .expectVariable("callbackMsg$.duration", 600L)
                .expectVariable("callbackMsg$.termchar", "#")
                .expectNoClipping()
                .expectHeard("rendered audio ok")
                .expectExit()
                .exportTrace(outputDir);

        VirtualVxmlMedia.AudioStats stats = call.media().computeIvrAudioStats();
        System.out.println("=== VXML Playwright Demo Completed ===");
        System.out.printf("Virtual call duration : %d ms (executed in real-time < 1s)%n", call.elapsed().toMillis());
        System.out.printf("Captured events       : %d%n", call.events().size());
        System.out.printf("IVR rendered audio    : %d ms (active=%d ms, peak=%d, clipped=%d)%n",
                stats.durationMs(), stats.activeAudioMs(), stats.peakAmplitude(), stats.clippingSamples());
        System.out.println("Trace bundle exported :");
        System.out.println("  HTML Viewer : " + outputDir.toAbsolutePath().resolve("trace.html"));
        System.out.println("  Stereo WAV  : " + outputDir.toAbsolutePath().resolve("call.wav"));
        System.out.println("  JSON Events : " + outputDir.toAbsolutePath().resolve("trace.json"));
    }
}
