package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.grammar.GrammarMatchResult;
import net.pilgrim.vxml.grammar.VxmlGrammarMatcher;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.AsrClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

/**
 * Handles caller DTMF, speech utterance, and raw PCM audio input for a {@link VxmlSession},
 * including barge-in evaluation, SRGS/built-in grammar matching, {@code recordutterance}
 * capture, and {@code application.lastresult$} shadow variable updates.
 */
final class VxmlInputProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlInputProcessor.class);

    interface Host {
        String getCallId();
        String getCurrentDocUri();
        VxmlSession.State getState();
        VxmlMedia getMedia();
        VxmlField getActiveField();
        void clearActiveField();
        VxmlRecord getActiveRecord();
        VxmlSpeaker getActiveSpeaker();
        VxmlSession getActiveSubdialogSession();
        boolean isDfpActive();
        boolean sendDfpEvent(String eventName, Object data);
        void emit(VxmlTraceEvent.Type type, Map<String, Object> attrs);
        void captureMarkOnBargeIn();
        void beginRecording(VxmlRecord record);
        void finishRecording(Character termChar);
        void completeSpeakerCapture();
        void appendSpeakerAudio(byte[] pcmAudio);
        void handleGoto(String target);
        void executeFilled(List<VxmlExecutable> executables, Runnable onContinue);
        void handleNoMatch();
        void runFia();
        void scheduleNoInput(long timeoutMs);
        void cancelNoInput();
        <T> void subscribeTracked(Mono<T> mono, java.util.function.Consumer<T> onNext, java.util.function.Consumer<Throwable> onError);
    }

    private final Host host;
    private final VxmlScopeManager scopes;
    private final VxmlDocumentLoader documentLoader;
    private final VxmlGrammarMatcher grammarMatcher;
    private final AsrClient asrClient;

    private final StringBuilder dtmfBuffer = new StringBuilder();
    private final ByteArrayOutputStream utteranceRecordingBuffer = new ByteArrayOutputStream();

    VxmlInputProcessor(Host host,
                       VxmlScopeManager scopes,
                       VxmlDocumentLoader documentLoader,
                       VxmlGrammarMatcher grammarMatcher,
                       AsrClient asrClient) {
        this.host = host;
        this.scopes = scopes;
        this.documentLoader = documentLoader;
        this.grammarMatcher = grammarMatcher;
        this.asrClient = asrClient;
    }

    void resetBuffers() {
        dtmfBuffer.setLength(0);
        utteranceRecordingBuffer.reset();
    }

    void clearDtmfBuffer() {
        dtmfBuffer.setLength(0);
    }

    void onDtmf(char digit) {
        if (host.getState() == VxmlSession.State.TERMINATED) return;
        if (host.getActiveSubdialogSession() != null) {
            host.getActiveSubdialogSession().onDtmf(digit);
            return;
        }

        VxmlField activeField = host.getActiveField();
        LOG.info("Received DTMF '{}' for Call-ID: {} (activeField: {}, state: {})",
                digit, host.getCallId(), activeField != null ? activeField.getName() : "none", host.getState());
        host.emit(VxmlTraceEvent.Type.DTMF_RECEIVED, Map.of("digit", String.valueOf(digit)));

        VxmlMedia media = host.getMedia();
        if (media != null && media.isAudioPlaying()) {
            boolean allowed = media.isBargeInAllowed();
            host.emit(VxmlTraceEvent.Type.BARGE_IN, Map.of("digit", String.valueOf(digit), "allowed", allowed));
            if (allowed) {
                host.captureMarkOnBargeIn();
                media.stopAudio();
                if (host.getActiveRecord() != null && host.getState() != VxmlSession.State.RECORDING) {
                    host.beginRecording(host.getActiveRecord());
                }
            } else {
                return;
            }
        }

        if (host.isDfpActive() && host.getState() == VxmlSession.State.WAITING_FOR_EVENT) {
            if (host.sendDfpEvent("dtmf." + digit, String.valueOf(digit))) {
                return;
            }
            host.sendDfpEvent("dtmf", String.valueOf(digit));
            return;
        }

        host.cancelNoInput();

        if (host.getState() == VxmlSession.State.VERIFYING_SPEAKER && host.getActiveSpeaker() != null) {
            host.completeSpeakerCapture();
            return;
        }

        dtmfBuffer.append(digit);

        VxmlRecord activeRecord = host.getActiveRecord();
        if (host.getState() == VxmlSession.State.RECORDING && activeRecord != null && activeRecord.isDtmfterm()) {
            LOG.info("DTMF '{}' terminated recording for Call-ID: {}", digit, host.getCallId());
            host.finishRecording(digit);
            return;
        }

        if (activeField == null) return;

        GrammarMatchResult result = grammarMatcher.match(activeField, dtmfBuffer.toString(), this::resolveGrammarSrc);
        if (result.isMatch()) {
            String rawInput = dtmfBuffer.toString();
            dtmfBuffer.setLength(0);
            completeFieldMatch(activeField, rawInput, result.getValue(), "dtmf", result.getNextTarget());
        } else if (result.isIncomplete()) {
            host.scheduleNoInput(5000L);
        } else if (result.isNoMatch()) {
            String rawInput = dtmfBuffer.toString();
            host.emit(VxmlTraceEvent.Type.GRAMMAR_NOMATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "input", rawInput,
                    "mode", "dtmf"));
            updateLastResult(activeField, rawInput, null, 0.0, "dtmf");
            dtmfBuffer.setLength(0);
            host.handleNoMatch();
        }
    }

    void onSpeech(String utterance) {
        if (host.getState() == VxmlSession.State.TERMINATED || utterance == null || utterance.isBlank()) return;
        if (host.getActiveSubdialogSession() != null) {
            host.getActiveSubdialogSession().onSpeech(utterance);
            return;
        }

        VxmlField activeField = host.getActiveField();
        LOG.info("Received speech utterance '{}' for Call-ID: {} (activeField: {}, state: {})",
                utterance, host.getCallId(), activeField != null ? activeField.getName() : "none", host.getState());

        VxmlMedia media = host.getMedia();
        if (media != null && media.isAudioPlaying()) {
            if (media.isBargeInAllowed()) {
                host.captureMarkOnBargeIn();
                media.stopAudio();
            } else {
                return;
            }
        }

        if (host.isDfpActive() && host.getState() == VxmlSession.State.WAITING_FOR_EVENT) {
            if (host.sendDfpEvent("speech.match", utterance)) {
                return;
            }
            host.sendDfpEvent("speech", utterance);
            return;
        }

        host.cancelNoInput();
        if (activeField == null) return;

        host.emit(VxmlTraceEvent.Type.SPEECH_RECEIVED, Map.of("utterance", utterance));
        GrammarMatchResult result = grammarMatcher.matchVoice(activeField, utterance, this::resolveGrammarSrc);

        if (result.isMatch()) {
            completeFieldMatch(activeField, utterance, result.getValue(), "voice", result.getNextTarget());
        } else {
            host.emit(VxmlTraceEvent.Type.GRAMMAR_NOMATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "input", utterance,
                    "mode", "voice"));
            updateLastResult(activeField, utterance, null, 0.0, "voice");
            LOG.info("Utterance '{}' did not match active field '{}'", utterance, activeField.getName());
            host.handleNoMatch();
        }
    }

    void onAudioInput(byte[] pcmAudio, Object sessionLock, java.util.function.Consumer<String> speechCallback) {
        if (host.getState() == VxmlSession.State.TERMINATED || pcmAudio == null || pcmAudio.length == 0) return;
        if (host.getActiveSubdialogSession() != null) {
            host.getActiveSubdialogSession().onAudioInput(pcmAudio);
            return;
        }

        final VxmlField fieldSnapshot;
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.VERIFYING_SPEAKER && host.getActiveSpeaker() != null) {
                host.appendSpeakerAudio(pcmAudio);
                return;
            }
            fieldSnapshot = host.getActiveField();
            if (fieldSnapshot == null) {
                return;
            }
            if (scopes.isRecordUtteranceEnabled(fieldSnapshot)) {
                int remaining = VxmlAudioProcessor.MAX_AUDIO_BYTES - utteranceRecordingBuffer.size();
                if (remaining > 0) {
                    utteranceRecordingBuffer.write(pcmAudio, 0, Math.min(pcmAudio.length, remaining));
                }
            }
        }

        String grammarSpec = resolveActiveGrammarSpec(fieldSnapshot);
        host.subscribeTracked(
                asrClient.recognize(pcmAudio, grammarSpec),
                recognizedText -> {
                    if (recognizedText != null && !recognizedText.isBlank()) {
                        speechCallback.accept(recognizedText);
                    }
                },
                error -> LOG.warn("ASR recognition error for Call-ID {}: {}", host.getCallId(), error.getMessage())
        );
    }

    private void completeFieldMatch(VxmlField field, String rawInput, String value, String mode, String nextTarget) {
        host.emit(VxmlTraceEvent.Type.GRAMMAR_MATCH, Map.of(
                "field", field.getName() != null ? field.getName() : "",
                "value", value != null ? value : "",
                "mode", mode));
        scopes.dialogScope().put(field.getName(), value);
        scopes.dialogScope().put(field.getName() + "$.utterance", rawInput);
        scopes.dialogScope().put(field.getName() + "$.confidence", 1.0);
        scopes.dialogScope().put(field.getName() + "$.inputmode", mode);
        updateLastResult(field, rawInput, value, 1.0, mode);

        if (nextTarget != null) {
            host.handleGoto(nextTarget);
            return;
        }

        if (field.getFilled() != null) {
            host.executeFilled(field.getFilled().getExecutables(), () -> {
                host.clearActiveField();
                host.runFia();
            });
            return;
        }

        host.clearActiveField();
        host.runFia();
    }

    private void updateLastResult(VxmlField field, String utterance, String interpretation, double confidence, String inputMode) {
        VxmlScopeManager.LastResultMap lastResult = scopes.lastResult();
        lastResult.put("utterance", utterance != null ? utterance : "");
        lastResult.put("interpretation", interpretation != null ? interpretation : "");
        lastResult.put("confidence", confidence);
        lastResult.put("inputmode", inputMode != null ? inputMode : "");

        if (scopes.isRecordUtteranceEnabled(field)) {
            byte[] recording = utteranceRecordingBuffer.toByteArray();
            long durationMs = recording.length > 0
                    ? Math.max(1L, recording.length / VxmlAudioProcessor.BYTES_PER_MS)
                    : 0L;
            lastResult.put("recording", recording);
            lastResult.put("recordingsize", recording.length);
            lastResult.put("recordingduration", durationMs);
            utteranceRecordingBuffer.reset();
        }
    }

    private String resolveGrammarSrc(VxmlGrammar grammar) {
        if (grammar == null) return null;
        if (grammar.getSrcExpr() != null && !grammar.getSrcExpr().isBlank()) {
            Object val = scopes.eval(grammar.getSrcExpr());
            if (val != null && !val.toString().isBlank()) {
                return documentLoader.resolveUri(host.getCurrentDocUri(), val.toString());
            }
        }
        if (grammar.getSrc() != null && !grammar.getSrc().isBlank()) {
            return documentLoader.resolveUri(host.getCurrentDocUri(), grammar.getSrc());
        }
        return null;
    }

    private String resolveActiveGrammarSpec(VxmlField field) {
        if (field == null) return null;
        for (VxmlGrammar g : field.getGrammars()) {
            if (!"dtmf".equalsIgnoreCase(g.getMode())) {
                if (g.getInlineContent() != null && !g.getInlineContent().isBlank()) {
                    return g.getInlineContent();
                }
                String resolved = resolveGrammarSrc(g);
                if (resolved != null && !resolved.isBlank()) {
                    return resolved;
                }
            }
        }
        return (field.getType() != null && !field.getType().isBlank()) ? field.getType() : null;
    }
}
