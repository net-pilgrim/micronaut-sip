package net.pilgrim.vxml.test;

import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.runtime.VxmlTraceEvent;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.TtsClient;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * Playwright-style fluent driver and assertion API for testing rendered VoiceXML sessions
 * on a deterministic virtual clock and virtual audio timeline.
 */
public final class VxmlCall {

    private final String callId;
    private final VirtualClockScheduler scheduler;
    private final VirtualVxmlMedia media;
    private final VxmlSession session;
    private final List<VxmlTraceEvent> events;
    private final AsrClient verifierAsr;

    private VxmlCall(String callId,
                     VirtualClockScheduler scheduler,
                     VirtualVxmlMedia media,
                     VxmlSession session,
                     List<VxmlTraceEvent> events,
                     AsrClient verifierAsr) {
        this.callId = callId;
        this.scheduler = scheduler;
        this.media = media;
        this.session = session;
        this.events = events;
        this.verifierAsr = verifierAsr;
    }

    public static Builder fromXml(String xml) {
        try {
            VxmlDocument doc = new VxmlParser().parse(xml);
            return new Builder(doc, "inline:vxml");
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse VoiceXML document", e);
        }
    }

    public static Builder fromDocument(VxmlDocument doc, String uri) {
        return new Builder(doc, uri);
    }

    // --- Driving actions ---

    public VxmlCall advance(Duration duration) {
        scheduler.advance(duration);
        return this;
    }

    /**
     * Auto-waits (by advancing virtual time in 20 ms steps) until active prompt audio finishes.
     */
    public VxmlCall waitForPromptEnd(Duration maxWait) {
        long deadline = scheduler.elapsedMillis() + maxWait.toMillis();
        while (media.isAudioPlaying() && scheduler.elapsedMillis() < deadline) {
            scheduler.advanceMillis(VirtualVxmlMedia.FRAME_MS);
        }
        if (media.isAudioPlaying()) {
            throw new AssertionError("Prompt audio still playing after " + maxWait + formatTimeline());
        }
        return this;
    }

    /**
     * Auto-waits (by advancing virtual time in 20 ms steps) until the session reaches {@code expected}.
     */
    public VxmlCall waitForState(VxmlSession.State expected, Duration maxWait) {
        long deadline = scheduler.elapsedMillis() + maxWait.toMillis();
        while (session.getState() != expected && scheduler.elapsedMillis() < deadline) {
            scheduler.advanceMillis(VirtualVxmlMedia.FRAME_MS);
        }
        return expectState(expected);
    }

    public VxmlCall pressDtmf(char digit) {
        media.injectDtmf(digit);
        return this;
    }

    /**
     * Advances {@code afterOffset} into the currently playing prompt, verifies audio is still playing,
     * and injects the DTMF digit to test barge-in behavior.
     */
    public VxmlCall bargeInDtmf(char digit, Duration afterOffset) {
        expectAudioPlaying(true);
        scheduler.advance(afterOffset);
        expectAudioPlaying(true);
        media.injectDtmf(digit);
        return this;
    }

    /**
     * Injects a recognized speech utterance directly into the active field.
     */
    public VxmlCall say(String utterance) {
        media.stampCallerSpeechMarker(Math.max(120, utterance.length() * 25));
        session.onSpeech(utterance);
        return this;
    }

    /**
     * Injects raw 8 kHz 16-bit mono PCM-16LE audio into the media stream (feeds ASR and active {@code <record>}).
     */
    public VxmlCall speakAudio(byte[] pcmAudio) {
        media.injectAudio(pcmAudio);
        return this;
    }

    public VxmlCall hangup() {
        session.terminate();
        return this;
    }

    // --- Assertions ---

    public VxmlCall expectState(VxmlSession.State expected) {
        if (session.getState() != expected) {
            throw new AssertionError("Expected state " + expected + " but was " + session.getState() + formatTimeline());
        }
        return this;
    }

    public VxmlCall expectAudioPlaying(boolean expected) {
        if (media.isAudioPlaying() != expected) {
            throw new AssertionError("Expected isAudioPlaying=" + expected + " but was " + media.isAudioPlaying() + formatTimeline());
        }
        return this;
    }

    public VxmlCall expectEvent(VxmlTraceEvent.Type type) {
        return expectEvent(type, e -> true);
    }

    public VxmlCall expectEvent(VxmlTraceEvent.Type type, Predicate<VxmlTraceEvent> predicate) {
        boolean found = events.stream().anyMatch(e -> e.type() == type && predicate.test(e));
        if (!found) {
            throw new AssertionError("Expected event " + type + " matching predicate, not found." + formatTimeline());
        }
        return this;
    }

    public VxmlCall expectVariable(String name, Object expected) {
        Object actual = session.getDialogScope().containsKey(name)
                ? session.getDialogScope().get(name)
                : session.getDocumentScope().get(name);
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected variable '" + name + "'=" + expected + " but was " + actual + formatTimeline());
        }
        return this;
    }

    public VxmlCall expectExit() {
        return expectState(VxmlSession.State.TERMINATED)
                .expectEvent(VxmlTraceEvent.Type.SESSION_TERMINATED);
    }

    public VxmlCall expectNoClipping() {
        VirtualVxmlMedia.AudioStats stats = media.computeIvrAudioStats();
        if (stats.clippingSamples() > 0) {
            throw new AssertionError("Detected " + stats.clippingSamples() + " clipped PCM samples in IVR audio" + formatTimeline());
        }
        return this;
    }

    public VxmlCall expectNoDeadAir(Duration maxAllowedSilence) {
        VirtualVxmlMedia.AudioStats stats = media.computeIvrAudioStats();
        if (stats.maxSilenceMs() > maxAllowedSilence.toMillis()) {
            throw new AssertionError("Detected " + stats.maxSilenceMs() + " ms silence (max allowed "
                    + maxAllowedSilence.toMillis() + " ms)" + formatTimeline());
        }
        return this;
    }

    /**
     * Perceptual verification: runs the most recent rendered IVR prompt PCM through the configured
     * verifier {@link AsrClient} and asserts that the heard transcript contains {@code expectedSubstring}.
     */
    public VxmlCall expectHeard(String expectedSubstring) {
        return expectHeard(expectedSubstring, verifierAsr);
    }

    public VxmlCall expectHeard(String expectedSubstring, AsrClient verifier) {
        return expectHeardMatching(
                transcript -> transcript.toLowerCase(java.util.Locale.ROOT)
                        .contains(expectedSubstring.toLowerCase(java.util.Locale.ROOT)),
                "contains '" + expectedSubstring + "'",
                verifier,
                false);
    }

    /**
     * Perceptual verification over the entire call's rendered IVR PCM audio.
     */
    public VxmlCall expectCallTranscriptContains(String expectedSubstring) {
        return expectHeardMatching(
                transcript -> transcript.toLowerCase(java.util.Locale.ROOT)
                        .contains(expectedSubstring.toLowerCase(java.util.Locale.ROOT)),
                "call transcript contains '" + expectedSubstring + "'",
                verifierAsr,
                true);
    }

    /**
     * Fuzzy perceptual verification tolerant of ASR punctuation, casing, and minor transcription noise.
     * Asserts that at least {@code minWordOverlap} (0.0–1.0) of the normalized expected tokens appear in the transcript.
     */
    public VxmlCall expectHeardFuzzy(String expectedUtterance, double minWordOverlap) {
        return expectHeardFuzzy(expectedUtterance, minWordOverlap, verifierAsr);
    }

    public VxmlCall expectHeardFuzzy(String expectedUtterance, double minWordOverlap, AsrClient verifier) {
        return expectHeardMatching(
                transcript -> wordOverlap(expectedUtterance, transcript) >= minWordOverlap,
                String.format(java.util.Locale.ROOT, "fuzzy match >= %.0f%% for '%s'", minWordOverlap * 100.0, expectedUtterance),
                verifier,
                false);
    }

    static double wordOverlap(String expected, String actual) {
        java.util.Set<String> expTokens = tokenize(expected);
        if (expTokens.isEmpty()) return 1.0;
        java.util.Set<String> actTokens = tokenize(actual);
        long hits = expTokens.stream().filter(actTokens::contains).count();
        return (double) hits / expTokens.size();
    }

    private static java.util.Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) return java.util.Set.of();
        String cleaned = text.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .trim();
        if (cleaned.isEmpty()) return java.util.Set.of();
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String tok : cleaned.split("\\s+")) {
            out.add(normalizeDigitWord(tok));
        }
        return out;
    }

    private static String normalizeDigitWord(String token) {
        return switch (token) {
            case "zero" -> "0";
            case "one" -> "1";
            case "two" -> "2";
            case "three" -> "3";
            case "four" -> "4";
            case "five" -> "5";
            case "six" -> "6";
            case "seven" -> "7";
            case "eight" -> "8";
            case "nine" -> "9";
            default -> token;
        };
    }

    public VxmlCall expectHeardMatching(Predicate<String> matcher, String description) {
        return expectHeardMatching(matcher, description, verifierAsr, false);
    }

    private VxmlCall expectHeardMatching(Predicate<String> matcher,
                                         String description,
                                         AsrClient verifier,
                                         boolean fullCall) {
        if (verifier == null) {
            throw new IllegalStateException("No verifier AsrClient configured (use .withVerifierAsr(...) or pass one)");
        }
        byte[] pcm = fullCall ? media.getIvrAudioPcm() : media.getLastPromptAudioPcm();
        if (pcm.length == 0) {
            pcm = media.getIvrAudioPcm();
        }
        if (pcm.length == 0) {
            throw new AssertionError("No rendered IVR audio available to verify (" + description + ")" + formatTimeline());
        }
        String heard = verifier.recognize(pcm, null).block(Duration.ofSeconds(10));
        String normalized = heard != null ? heard : "";
        if (!matcher.test(normalized)) {
            throw new AssertionError("Expected heard audio " + description + " but recognizer heard: '"
                    + normalized + "'" + formatTimeline());
        }
        return this;
    }

    // --- Accessors & Trace Export ---

    public List<VxmlTraceEvent> events() {
        return Collections.unmodifiableList(events);
    }

    public VirtualVxmlMedia media() {
        return media;
    }

    public VxmlSession session() {
        return session;
    }

    public Duration elapsed() {
        return scheduler.elapsed();
    }

    public VxmlCall exportTrace(Path outputDir) throws IOException {
        VxmlTraceExporter.export(outputDir, callId, scheduler.startInstant(), events, media);
        return this;
    }

    private String formatTimeline() {
        StringBuilder sb = new StringBuilder("\n--- VXML Call Timeline (callId=").append(callId)
                .append(", elapsed=").append(scheduler.elapsedMillis()).append("ms) ---\n");
        long t0 = scheduler.startInstant().toEpochMilli();
        for (VxmlTraceEvent e : events) {
            sb.append(String.format("  +%5dms %-18s %s%n",
                    e.timestamp().toEpochMilli() - t0, e.type(), e.attributes()));
        }
        return sb.toString();
    }

    public static final class Builder {
        private final VxmlDocument document;
        private final String uri;
        private String callId = "vxml-test-call";
        private VxmlDocumentLoader documentLoader;
        private VxmlAudioLoader audioLoader;
        private TtsClient ttsClient;
        private AsrClient asrClient;
        private AsrClient verifierAsr;
        private Runnable onDialogComplete;

        Builder(VxmlDocument document, String uri) {
            this.document = Objects.requireNonNull(document, "document");
            this.uri = uri;
        }

        public Builder withCallId(String callId) { this.callId = callId; return this; }
        public Builder withDocumentLoader(VxmlDocumentLoader loader) { this.documentLoader = loader; return this; }
        public Builder withAudioLoader(VxmlAudioLoader loader) { this.audioLoader = loader; return this; }
        public Builder withTts(TtsClient tts) { this.ttsClient = tts; return this; }
        public Builder withAsr(AsrClient asr) { this.asrClient = asr; return this; }
        public Builder withVerifierAsr(AsrClient verifierAsr) { this.verifierAsr = verifierAsr; return this; }
        public Builder onDialogComplete(Runnable callback) { this.onDialogComplete = callback; return this; }

        public VxmlCall dial() {
            VirtualClockScheduler scheduler = new VirtualClockScheduler();
            VirtualVxmlMedia media = new VirtualVxmlMedia(scheduler);
            List<VxmlTraceEvent> events = new CopyOnWriteArrayList<>();

            VxmlSession session = new VxmlSession(
                    callId,
                    document,
                    uri,
                    documentLoader,
                    audioLoader,
                    ttsClient,
                    asrClient,
                    media,
                    onDialogComplete,
                    scheduler.clock(),
                    scheduler,
                    events::add);

            session.start();
            return new VxmlCall(callId, scheduler, media, session, events, verifierAsr);
        }
    }
}
