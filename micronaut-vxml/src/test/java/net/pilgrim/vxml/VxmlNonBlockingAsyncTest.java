package net.pilgrim.vxml;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.speech.SpeakerVerificationClient;
import net.pilgrim.vxml.speech.TtsClient;
import net.pilgrim.vxml.storage.TtsProtocolHandler;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link VxmlSession} and {@link TtsProtocolHandler} execute asynchronous
 * TTS synthesis and speaker verification reactively without blocking threads or holding session locks.
 */
class VxmlNonBlockingAsyncTest {

    private final VxmlParser parser = new VxmlParser();

    @Test
    void asyncTtsSynthesisDoesNotBlockSessionStart() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <form id="main">
                    <block>
                      <prompt>Hello async world</prompt>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;
        VxmlDocument doc = parser.parse(xml);

        Sinks.One<byte[]> ttsSink = Sinks.one();
        TtsClient asyncTts = (text, voice, locale) -> ttsSink.asMono();

        CountDownLatch playedLatch = new CountDownLatch(1);
        CountDownLatch completedLatch = new CountDownLatch(1);
        AtomicReference<byte[]> playedBytes = new AtomicReference<>();

        VxmlMedia media = new VxmlMedia() {
            @Override
            public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                playedBytes.set(pcmAudio);
                playedLatch.countDown();
                if (onFinished != null) onFinished.run();
            }
            @Override public void stopAudio() {}
            @Override public boolean isAudioPlaying() { return false; }
            @Override public boolean isBargeInAllowed() { return true; }
        };

        VxmlSession session = VxmlSession.builder()
                .callId("async-tts-1")
                .document(doc)
                .ttsClient(asyncTts)
                .media(media)
                .onDialogComplete(completedLatch::countDown)
                .build();

        // If VxmlSession called .block(), this would deadlock until timeout because ttsSink has not emitted yet!
        long startMs = System.currentTimeMillis();
        session.start();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs < 500, "start() must return immediately without blocking on async TTS, took " + elapsedMs + "ms");
        assertEquals(VxmlSession.State.RUNNING, session.getState());
        assertEquals(1, playedLatch.getCount(), "Audio should not play before async TTS emits");

        // Now complete async TTS emission
        byte[] samplePcm = new byte[]{1, 2, 3, 4};
        ttsSink.tryEmitValue(samplePcm);

        assertTrue(playedLatch.await(2, TimeUnit.SECONDS), "Async TTS audio should play once emitted");
        assertArrayEquals(samplePcm, playedBytes.get());
        assertTrue(completedLatch.await(2, TimeUnit.SECONDS), "Dialog should complete after async prompt finishes");
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void asyncSpeakerVerificationDoesNotBlockAndCancelsOnTerminate() throws Exception {
        String xml = """
                <voicexml version="3.0">
                  <form id="verify">
                    <speaker name="auth" mode="verify" claimant="alice" threshold="0.7" maxtime="10s">
                      <filled>
                        <exit/>
                      </filled>
                    </speaker>
                  </form>
                </voicexml>
                """;
        VxmlDocument doc = parser.parse(xml);

        Sinks.One<SpeakerVerificationClient.SpeakerVerificationResult> verifySink = Sinks.one();
        CountDownLatch completedLatch = new CountDownLatch(1);

        VxmlSession session = VxmlSession.builder()
                .callId("async-siv-1")
                .document(doc)
                .speakerVerificationClient((pcm, mode, claimant, threshold) -> verifySink.asMono())
                .onDialogComplete(completedLatch::countDown)
                .build();

        session.start();
        assertEquals(VxmlSession.State.VERIFYING_SPEAKER, session.getState());

        // If onSpeakerCaptureComplete() called .block(), this would stall until timeout!
        long startMs = System.currentTimeMillis();
        session.onSpeakerCaptureComplete();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs < 500, "onSpeakerCaptureComplete() must not block on async verification");
        assertNotEquals(VxmlSession.State.TERMINATED, session.getState());

        verifySink.tryEmitValue(SpeakerVerificationClient.SpeakerVerificationResult.accepted("alice", 0.92));

        assertTrue(completedLatch.await(2, TimeUnit.SECONDS));
        assertEquals("accepted", session.getDialogScope().get("auth"));
        assertEquals(0.92, session.getDialogScope().get("auth$.score"));
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void terminateCancelsInFlightAsyncTts() throws Exception {
        String xml = """
                <vxml version="2.1">
                  <form id="main">
                    <block>
                      <prompt>Waiting forever</prompt>
                      <exit/>
                    </block>
                  </form>
                </vxml>
                """;
        VxmlDocument doc = parser.parse(xml);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        TtsClient neverCompletingTts = (text, voice, locale) ->
                Mono.<byte[]>never().doOnCancel(() -> cancelled.set(true));

        VxmlSession session = VxmlSession.builder()
                .callId("async-cancel-1")
                .document(doc)
                .ttsClient(neverCompletingTts)
                .build();

        session.start();
        assertFalse(cancelled.get());

        session.terminate();
        assertTrue(cancelled.get(), "terminate() must dispose in-flight async TTS subscription");
        assertEquals(VxmlSession.State.TERMINATED, session.getState());
    }

    @Test
    void ttsProtocolHandlerSupportsReadAsyncWithoutBlocking() throws Exception {
        byte[] expected = new byte[]{10, 20, 30, 40};

        // 1. Synchronous client works via both read() and readAsync()
        TtsProtocolHandler syncHandler = new TtsProtocolHandler((text, v, l) -> Mono.just(expected));
        assertArrayEquals(expected, syncHandler.read(URI.create("tts:hello")));
        assertArrayEquals(expected, syncHandler.readAsync(URI.create("tts:hello")).block(Duration.ofSeconds(1)));

        // 2. Async client works via readAsync() and fails fast (never blocks) via legacy read()
        TtsProtocolHandler asyncHandler = new TtsProtocolHandler((text, v, l) ->
                Mono.delay(Duration.ofMillis(20)).thenReturn(expected));
        assertThrows(IOException.class, () -> asyncHandler.read(URI.create("tts:hello")));
        assertArrayEquals(expected, asyncHandler.readAsync(URI.create("tts:hello")).block(Duration.ofSeconds(2)));
    }
}
