package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.eval.VxmlExpressionEvaluator;
import net.pilgrim.vxml.grammar.GrammarMatchResult;
import net.pilgrim.vxml.grammar.VxmlGrammarMatcher;
import net.pilgrim.vxml.loader.DefaultVxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.DefaultAsrClient;
import net.pilgrim.vxml.speech.ToneGenerator;
import net.pilgrim.vxml.speech.TtsClient;
import net.pilgrim.vxml.media.VxmlMedia;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * State machine and Form Interpretation Algorithm (FIA) execution engine
 * for an active VoiceXML 2.1 session bound to a SIP Call-ID.
 */
public class VxmlSession implements VxmlInterpreter {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlSession.class);

    private static final ScheduledExecutorService TIMER_SCHEDULER = Executors.newScheduledThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors()),
            r -> {
                Thread t = new Thread(r, "vxml-timer");
                t.setDaemon(true);
                return t;
            }
    );

    public enum State {
        READY,
        RUNNING,
        PLAYING_PROMPT,
        WAITING_FOR_INPUT,
        RECORDING,
        TERMINATED
    }

    private final String callId;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private volatile VxmlTraceListener traceListener;
    private final VxmlDocumentLoader documentLoader;
    private final VxmlAudioLoader audioLoader;
    private final TtsClient ttsClient;
    private final AsrClient asrClient;
    private final VxmlGrammarMatcher grammarMatcher;
    private volatile VxmlMedia media;
    private final Runnable onDialogComplete;

    private final Map<String, Object> sessionScope = new ConcurrentHashMap<>();
    private final Map<String, Object> documentScope = new ConcurrentHashMap<>();
    private final Map<String, Object> dialogScope = new ConcurrentHashMap<>();
    private final Set<String> executedBlocks = ConcurrentHashMap.newKeySet();

    private VxmlDocument currentDoc;
    private String currentDocUri;
    private VxmlForm currentForm;
    private VxmlField activeField;
    private VxmlRecord activeRecord;
    private final StringBuilder dtmfBuffer = new StringBuilder();

    private volatile State state = State.READY;
    private final AtomicBoolean terminated = new AtomicBoolean(false);
    private ScheduledFuture<?> noInputTimer;
    private ScheduledFuture<?> recordingTimer;
    private long recordingStartTime;

    public VxmlSession(String callId,
                       VxmlDocument initialDoc,
                       String initialDocUri,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       AsrClient asrClient,
                       VxmlMedia media,
                       Runnable onDialogComplete,
                       Clock clock,
                       ScheduledExecutorService scheduler,
                       VxmlTraceListener traceListener) {
        this.callId = Objects.requireNonNull(callId, "callId cannot be null");
        this.currentDoc = Objects.requireNonNull(initialDoc, "initialDoc cannot be null");
        this.currentDocUri = initialDocUri;
        this.documentLoader = documentLoader != null ? documentLoader : new VxmlDocumentLoader();
        this.audioLoader = audioLoader != null ? audioLoader : new DefaultVxmlAudioLoader();
        this.ttsClient = ttsClient != null ? ttsClient : new net.pilgrim.vxml.speech.DefaultTtsClient();
        this.asrClient = asrClient != null ? asrClient : new net.pilgrim.vxml.speech.DefaultAsrClient();
        this.grammarMatcher = new VxmlGrammarMatcher(this.audioLoader);
        this.media = media != null ? media : VxmlMedia.noop();
        this.onDialogComplete = onDialogComplete;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.scheduler = scheduler != null ? scheduler : TIMER_SCHEDULER;
        this.traceListener = traceListener != null ? traceListener : VxmlTraceListener.NOOP;
        this.media.setDtmfListener(this::onDtmf);
        this.media.setAudioInputListener(this::onAudioInput);
    }

    public VxmlSession(String callId,
                       VxmlDocument initialDoc,
                       String initialDocUri,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       AsrClient asrClient,
                       VxmlMedia media,
                       Runnable onDialogComplete) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, asrClient, media, onDialogComplete, null, null, null);
    }

    public VxmlSession(String callId,
                       VxmlDocument initialDoc,
                       String initialDocUri,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       VxmlMedia media,
                       Runnable onDialogComplete) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null, media, onDialogComplete);
    }

    public VxmlSession(String callId,
                       VxmlDocument initialDoc,
                       String initialDocUri,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       VxmlMedia media) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null, media, null);
    }

    public VxmlSession(String callId,
                       VxmlDocument initialDoc,
                       String initialDocUri,
                       VxmlDocumentLoader documentLoader,
                       VxmlAudioLoader audioLoader,
                       TtsClient ttsClient,
                       VxmlOutputSink outputSink) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null,
                outputSink, outputSink != null ? outputSink::onDialogComplete : null);
    }

    public void setTraceListener(VxmlTraceListener traceListener) {
        this.traceListener = traceListener != null ? traceListener : VxmlTraceListener.NOOP;
    }

    private void setState(State newState) {
        State previous = this.state;
        if (previous != newState) {
            this.state = newState;
            emit(VxmlTraceEvent.Type.STATE_CHANGE, Map.of("from", previous.name(), "to", newState.name()));
        }
    }

    private void emit(VxmlTraceEvent.Type type, Map<String, Object> attributes) {
        VxmlTraceListener listener = this.traceListener;
        if (listener == null || listener == VxmlTraceListener.NOOP) {
            return;
        }
        try {
            listener.onEvent(new VxmlTraceEvent(clock.instant(), callId, type, attributes));
        } catch (Throwable t) {
            LOG.warn("Error in VxmlTraceListener for Call-ID {}: {}", callId, t.getMessage());
        }
    }

    public synchronized void start() {
        if (state != State.READY) {
            return;
        }
        emit(VxmlTraceEvent.Type.SESSION_START, Map.of("uri", currentDocUri != null ? currentDocUri : ""));
        setState(State.RUNNING);
        LOG.info("Starting VxmlSession for Call-ID: {}", callId);

        // 1. Initialize document scope
        initDocumentScope(currentDoc);

        // 2. Select initial form
        Optional<VxmlForm> initialForm = currentDoc.getFirstForm();
        if (initialForm.isEmpty()) {
            LOG.warn("No form found in VoiceXML document for Call-ID: {}. Terminating.", callId);
            terminate();
            return;
        }

        transitionToForm(initialForm.get());
        runFia();
    }

    private void initDocumentScope(VxmlDocument doc) {
        documentScope.clear();
        for (VxmlVar var : doc.getVars()) {
            if (sessionScope.containsKey(var.getName())) {
                documentScope.put(var.getName(), sessionScope.get(var.getName()));
                continue;
            }
            Object val = eval(var.getExpr());
            if (val != null) {
                documentScope.put(var.getName(), val);
            }
        }
    }

    private void transitionToForm(VxmlForm form) {
        this.currentForm = form;
        this.dialogScope.clear();
        this.executedBlocks.clear();
        this.activeField = null;
        this.dtmfBuffer.setLength(0);

        LOG.debug("Transitioned to form '{}' for Call-ID: {}", form.getId(), callId);
        emit(VxmlTraceEvent.Type.FORM_ENTER, Map.of("formId", form.getId() != null ? form.getId() : ""));

        // Initialize form-level variables
        for (VxmlFormItem item : form.getItems()) {
            if (item instanceof VxmlVar var) {
                if (!dialogScope.containsKey(var.getName()) && !sessionScope.containsKey(var.getName())) {
                    Object val = eval(var.getExpr());
                    if (val != null) {
                        dialogScope.put(var.getName(), val);
                    }
                }
            }
        }
    }

    /**
     * Executes the Form Interpretation Algorithm (FIA) main loop.
     */
    public synchronized void runFia() {
        if (state == State.TERMINATED) {
            return;
        }

        setState(State.RUNNING);

        while (state == State.RUNNING) {
            // Select Phase: find the next unsatisfied form item
            VxmlFormItem nextItem = selectNextItem();
            if (nextItem == null) {
                LOG.info("No more form items to execute in form '{}' for Call-ID: {}. Dialog complete.",
                        currentForm != null ? currentForm.getId() : "null", callId);
                terminate();
                return;
            }

            switch (nextItem) {
                case VxmlBlock block -> {
                    String blockKey = getItemKey(block);
                    executedBlocks.add(blockKey);

                    executeExecutablesAsync(block.getExecutables(), 0, control -> {
                        if (control.isExit()) {
                            terminate();
                        } else if (control.isGoto()) {
                            handleGoto(control.getGotoTarget());
                        } else {
                            runFia();
                        }
                    });
                    return;
                }
                case VxmlField field -> {
                    activeField = field;
                    dtmfBuffer.setLength(0);

                    // Play field prompts
                    byte[] promptAudio = renderPrompts(field.getPrompts());
                    boolean bargeIn = isBargeInAllowed(field.getPrompts());
                    long timeoutMs = getPromptTimeout(field.getPrompts());

                    emit(VxmlTraceEvent.Type.FIELD_ENTER, Map.of(
                            "field", field.getName() != null ? field.getName() : "",
                            "timeoutMs", timeoutMs,
                            "bargeIn", bargeIn));
                    setState(State.WAITING_FOR_INPUT);
                    startNoInputTimer(timeoutMs);

                    if (promptAudio.length > 0 && media != null) {
                        emit(VxmlTraceEvent.Type.PROMPT_PLAY, Map.of("bytes", promptAudio.length, "bargeIn", bargeIn));
                        media.playAudio(promptAudio, bargeIn, () -> {
                            emit(VxmlTraceEvent.Type.PROMPT_END, Map.of("bytes", promptAudio.length));
                        });
                    }
                    return;
                }
                case VxmlRecord record -> {
                    activeRecord = record;
                    activeField = null;

                    byte[] promptAudio = renderPrompts(record.getPrompts());
                    boolean bargeIn = isBargeInAllowed(record.getPrompts());

                    if (promptAudio.length > 0 && media != null) {
                        setState(State.RUNNING);
                        emit(VxmlTraceEvent.Type.PROMPT_PLAY, Map.of("bytes", promptAudio.length, "bargeIn", bargeIn));
                        media.playAudio(promptAudio, bargeIn, () -> {
                            emit(VxmlTraceEvent.Type.PROMPT_END, Map.of("bytes", promptAudio.length));
                            startRecordPhase(record);
                        });
                    } else {
                        startRecordPhase(record);
                    }
                    return;
                }
                case VxmlVar var -> {
                    // handled or skipped in selectNextItem / form items loop
                }
            }
        }
    }

    private synchronized void startRecordPhase(VxmlRecord record) {
        if (state == State.TERMINATED) {
            return;
        }
        if (record.isBeep() && media != null) {
            byte[] beep = ToneGenerator.generateTone(1000, 500);
            media.playAudio(beep, false, () -> beginRecording(record));
        } else {
            beginRecording(record);
        }
    }

    private synchronized void beginRecording(VxmlRecord record) {
        if (state == State.TERMINATED) {
            return;
        }
        setState(State.RECORDING);
        recordingStartTime = clock.millis();
        if (media != null) {
            media.startRecording();
        }

        long maxtimeMs = record.getMaxtimeMs();
        emit(VxmlTraceEvent.Type.RECORD_START, Map.of(
                "name", record.getName() != null ? record.getName() : "",
                "maxtimeMs", maxtimeMs));
        cancelRecordingTimer();
        recordingTimer = scheduler.schedule(() -> onRecordFinished(null), maxtimeMs, TimeUnit.MILLISECONDS);
    }

    private void cancelRecordingTimer() {
        if (recordingTimer != null) {
            recordingTimer.cancel(false);
            recordingTimer = null;
        }
    }

    public synchronized void onRecordFinished(Character termChar) {
        if (activeRecord == null || state != State.RECORDING) {
            return;
        }
        cancelRecordingTimer();

        VxmlRecord record = activeRecord;
        activeRecord = null;

        byte[] recordedBytes = (media != null) ? media.stopRecording() : new byte[0];
        long durationMs = Math.max(0, clock.millis() - recordingStartTime);
        String termCharStr = termChar != null ? String.valueOf(termChar) : "";

        dialogScope.put(record.getName(), recordedBytes);
        dialogScope.put(record.getName() + "$.termchar", termCharStr);
        dialogScope.put(record.getName() + "$.duration", durationMs);
        dialogScope.put(record.getName() + "$.size", recordedBytes.length);
        emit(VxmlTraceEvent.Type.RECORD_END, Map.of(
                "name", record.getName() != null ? record.getName() : "",
                "bytes", recordedBytes.length,
                "durationMs", durationMs,
                "termChar", termCharStr));

        LOG.info("VoiceXML <record name='{}'> completed (bytes: {}, termchar: '{}') for Call-ID: {}",
                record.getName(), recordedBytes.length, termChar != null ? termChar : "none", callId);

        if (record.getFilled() != null) {
            executeExecutablesAsync(record.getFilled().getExecutables(), 0, fc -> {
                if (fc.isExit()) {
                    terminate();
                } else if (fc.isGoto()) {
                    handleGoto(fc.getGotoTarget());
                } else {
                    setState(State.RUNNING);
                    runFia();
                }
            });
            return;
        }

        setState(State.RUNNING);
        runFia();
    }

    private VxmlFormItem selectNextItem() {
        if (currentForm == null) return null;

        for (int i = 0; i < currentForm.getItems().size(); i++) {
            VxmlFormItem item = currentForm.getItems().get(i);
            switch (item) {
                case VxmlVar var -> {
                    continue;
                }
                case VxmlBlock block -> {
                    String key = getItemKey(block);
                    if (!executedBlocks.contains(key)) {
                        if (VxmlExpressionEvaluator.evaluateCondition(block.getCond(), dialogScope, documentScope, sessionScope)) {
                            return block;
                        }
                    }
                }
                case VxmlField field -> {
                    if (!dialogScope.containsKey(field.getName())) {
                        if (VxmlExpressionEvaluator.evaluateCondition(field.getCond(), dialogScope, documentScope, sessionScope)) {
                            return field;
                        }
                    }
                }
                case VxmlRecord record -> {
                    if (!dialogScope.containsKey(record.getName())) {
                        if (VxmlExpressionEvaluator.evaluateCondition(record.getCond(), dialogScope, documentScope, sessionScope)) {
                            return record;
                        }
                    }
                }
            }
        }
        return null;
    }

    private String getItemKey(VxmlFormItem item) {
        return (currentForm != null ? currentForm.getId() : "") + ":" + item.getName() + ":" + System.identityHashCode(item);
    }

    /**
     * Handles inbound DTMF key presses from SIP INFO or RTP payload.
     */
    public synchronized void onDtmf(char digit) {
        if (state == State.TERMINATED) {
            return;
        }

        LOG.info("Received DTMF '{}' for Call-ID: {} (activeField: {}, state: {})",
                digit, callId, activeField != null ? activeField.getName() : "none", state);
        emit(VxmlTraceEvent.Type.DTMF_RECEIVED, Map.of("digit", String.valueOf(digit)));

        // Barge-in check: stop audio if currently playing and barge-in allowed
        if (media != null && media.isAudioPlaying()) {
            boolean allowed = media.isBargeInAllowed();
            emit(VxmlTraceEvent.Type.BARGE_IN, Map.of("digit", String.valueOf(digit), "allowed", allowed));
            if (allowed) {
                media.stopAudio();
                if (activeRecord != null && state != State.RECORDING) {
                    beginRecording(activeRecord);
                }
            } else {
                return; // Barge-in not permitted, ignore
            }
        }

        cancelNoInputTimer();
        dtmfBuffer.append(digit);

        // Check if recording is active and dtmfterm is enabled
        if (state == State.RECORDING && activeRecord != null) {
            if (activeRecord.isDtmfterm()) {
                LOG.info("DTMF '{}' terminated recording for Call-ID: {}", digit, callId);
                onRecordFinished(digit);
                return;
            }
        }

        if (activeField == null) {
            return;
        }

        GrammarMatchResult result = grammarMatcher.match(activeField, dtmfBuffer.toString());

        if (result.isMatch()) {
            String value = result.getValue();
            emit(VxmlTraceEvent.Type.GRAMMAR_MATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "value", value != null ? value : "",
                    "mode", "dtmf"));
            dialogScope.put(activeField.getName(), value);
            dtmfBuffer.setLength(0);

            if (result.getNextTarget() != null) {
                handleGoto(result.getNextTarget());
                return;
            }

            if (activeField.getFilled() != null) {
                executeExecutablesAsync(activeField.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else {
                        activeField = null;
                        runFia();
                    }
                });
                return;
            }

            activeField = null;
            runFia();
        } else if (result.isIncomplete()) {
            // Need more digits (e.g. 4-digit PIN), restart timeout
            startNoInputTimer(5000L);
        } else if (result.isNoMatch()) {
            emit(VxmlTraceEvent.Type.GRAMMAR_NOMATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "input", dtmfBuffer.toString(),
                    "mode", "dtmf"));
            dtmfBuffer.setLength(0);
            if (activeField.getNoMatch() != null) {
                executeExecutablesAsync(activeField.getNoMatch().getExecutables(), 0, control -> {
                    if (control.isExit()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else {
                        runFia();
                    }
                });
                return;
            }
            // Reprompt active field
            runFia();
        }
    }

    /**
     * Handles inbound speech recognition utterances from ASR or test events.
     */
    @Override
    public synchronized void onSpeech(String utterance) {
        if (state == State.TERMINATED || utterance == null || utterance.isBlank()) {
            return;
        }

        LOG.info("Received speech utterance '{}' for Call-ID: {} (activeField: {}, state: {})",
                utterance, callId, activeField != null ? activeField.getName() : "none", state);

        // Barge-in check: stop audio if currently playing and barge-in allowed
        if (media != null && media.isAudioPlaying()) {
            if (media.isBargeInAllowed()) {
                media.stopAudio();
            } else {
                return; // Barge-in not permitted, ignore
            }
        }

        cancelNoInputTimer();

        if (activeField == null) {
            return;
        }

        emit(VxmlTraceEvent.Type.SPEECH_RECEIVED, Map.of("utterance", utterance));
        GrammarMatchResult result = grammarMatcher.matchVoice(activeField, utterance);

        if (result.isMatch()) {
            String value = result.getValue();
            emit(VxmlTraceEvent.Type.GRAMMAR_MATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "value", value != null ? value : "",
                    "mode", "voice"));
            dialogScope.put(activeField.getName(), value);
            dialogScope.put(activeField.getName() + "$.utterance", utterance);
            dialogScope.put(activeField.getName() + "$.confidence", 1.0);

            if (result.getNextTarget() != null) {
                handleGoto(result.getNextTarget());
                return;
            }

            if (activeField.getFilled() != null) {
                executeExecutablesAsync(activeField.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else {
                        activeField = null;
                        runFia();
                    }
                });
                return;
            }

            activeField = null;
            runFia();
        } else {
            emit(VxmlTraceEvent.Type.GRAMMAR_NOMATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "input", utterance,
                    "mode", "voice"));
            LOG.info("Utterance '{}' did not match active field '{}'", utterance, activeField.getName());
            if (activeField.getNoMatch() != null) {
                executeExecutablesAsync(activeField.getNoMatch().getExecutables(), 0, control -> {
                    if (control.isExit()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else {
                        runFia();
                    }
                });
                return;
            }
            // Reprompt active field
            runFia();
        }
    }

    /**
     * Feeds incoming PCM-16LE audio bytes into the ASR recognizer for the active field grammar.
     */
    @Override
    public void onAudioInput(byte[] pcmAudio) {
        if (state == State.TERMINATED || pcmAudio == null || pcmAudio.length == 0 || activeField == null) {
            return;
        }

        String grammarSpec = resolveActiveGrammarSpec(activeField);
        asrClient.recognize(pcmAudio, grammarSpec)
                .subscribe(recognizedText -> {
                    if (recognizedText != null && !recognizedText.isBlank()) {
                        onSpeech(recognizedText);
                    }
                }, error -> {
                    LOG.warn("ASR recognition error for Call-ID {}: {}", callId, error.getMessage());
                });
    }

    private String resolveActiveGrammarSpec(VxmlField field) {
        if (field == null) return null;
        for (VxmlGrammar g : field.getGrammars()) {
            if (!"dtmf".equalsIgnoreCase(g.getMode())) {
                if (g.getInlineContent() != null && !g.getInlineContent().isBlank()) {
                    return g.getInlineContent();
                }
                if (g.getSrc() != null && !g.getSrc().isBlank()) {
                    return g.getSrc();
                }
            }
        }
        if (field.getType() != null && !field.getType().isBlank()) {
            return field.getType();
        }
        return null;
    }

    private void onNoInput() {
        synchronized (this) {
            if (state == State.TERMINATED || activeField == null) {
                return;
            }
            LOG.info("No-input timeout reached for field '{}' (Call-ID: {})", activeField.getName(), callId);
            emit(VxmlTraceEvent.Type.NO_INPUT, Map.of("field", activeField.getName() != null ? activeField.getName() : ""));
            if (activeField.getNoInput() != null) {
                executeExecutablesAsync(activeField.getNoInput().getExecutables(), 0, control -> {
                    if (control.isExit()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else {
                        runFia();
                    }
                });
                return;
            }
            runFia();
        }
    }

    private void handleGoto(String next) {
        if (next == null || next.isBlank()) {
            terminate();
            return;
        }

        String target = next.trim();
        LOG.info("Processing <goto next='{}'> for Call-ID: {}", target, callId);
        emit(VxmlTraceEvent.Type.TRANSITION, Map.of("target", target));

        if (target.startsWith("nextitem:")) {
            String itemName = target.substring("nextitem:".length());
            if (currentForm != null) {
                for (VxmlFormItem item : currentForm.getItems()) {
                    if (itemName.equals(item.getName())) {
                        if (item instanceof VxmlBlock block) {
                            String blockKey = getItemKey(block);
                            executedBlocks.add(blockKey);
                            executeExecutablesAsync(block.getExecutables(), 0, control -> {
                                if (control.isExit()) {
                                    terminate();
                                } else if (control.isGoto()) {
                                    handleGoto(control.getGotoTarget());
                                } else {
                                    runFia();
                                }
                            });
                            return;
                        } else if (item instanceof VxmlField field) {
                            activeField = field;
                            dtmfBuffer.setLength(0);
                            byte[] promptAudio = renderPrompts(field.getPrompts());
                            boolean bargeIn = isBargeInAllowed(field.getPrompts());
                            long timeoutMs = getPromptTimeout(field.getPrompts());
                            setState(State.WAITING_FOR_INPUT);
                            startNoInputTimer(timeoutMs);
                            if (promptAudio.length > 0 && media != null) {
                                media.playAudio(promptAudio, bargeIn, () -> {});
                            }
                            return;
                        } else if (item instanceof VxmlRecord record) {
                            activeRecord = record;
                            activeField = null;
                            byte[] promptAudio = renderPrompts(record.getPrompts());
                            boolean bargeIn = isBargeInAllowed(record.getPrompts());
                            if (promptAudio.length > 0 && media != null) {
                                setState(State.RUNNING);
                                media.playAudio(promptAudio, bargeIn, () -> startRecordPhase(record));
                            } else {
                                startRecordPhase(record);
                            }
                            return;
                        }
                    }
                }
            }
            runFia();
            return;
        }

        if (target.startsWith("#")) {
            Optional<VxmlForm> nextForm = currentDoc.findForm(target);
            if (nextForm.isPresent()) {
                transitionToForm(nextForm.get());
                runFia();
            } else {
                LOG.warn("Target form '{}' not found in current document for Call-ID: {}", target, callId);
                terminate();
            }
            return;
        }

        // Intra-document or external document reference
        String[] parts = target.split("#", 2);
        String docUri = parts[0];
        String formId = parts.length > 1 ? "#" + parts[1] : null;

        String resolvedUri = documentLoader.resolveUri(currentDocUri, docUri);
        try {
            VxmlDocument newDoc = documentLoader.loadDocument(resolvedUri);
            this.currentDoc = newDoc;
            this.currentDocUri = resolvedUri;
            initDocumentScope(newDoc);

            Optional<VxmlForm> targetForm = (formId != null) ? newDoc.findForm(formId) : newDoc.getFirstForm();
            if (targetForm.isPresent()) {
                transitionToForm(targetForm.get());
                runFia();
            } else {
                LOG.warn("Target form '{}' not found in loaded document '{}'", formId, resolvedUri);
                terminate();
            }
        } catch (Exception e) {
            LOG.error("Failed loading target VoiceXML document '{}' for Call-ID: {}", resolvedUri, callId, e);
            terminate();
        }
    }

    private FlowControl executeExecutables(List<VxmlExecutable> executables) {
        java.util.concurrent.atomic.AtomicReference<FlowControl> ref =
                new java.util.concurrent.atomic.AtomicReference<>(FlowControl.continueFlow());
        executeExecutablesAsync(executables, 0, ref::set);
        return ref.get();
    }

    private void executeExecutablesAsync(List<VxmlExecutable> executables, int startIndex, Consumer<FlowControl> onComplete) {
        if (executables == null || startIndex >= executables.size()) {
            if (onComplete != null) {
                onComplete.accept(FlowControl.continueFlow());
            }
            return;
        }

        for (int i = startIndex; i < executables.size(); i++) {
            VxmlExecutable exec = executables.get(i);
            switch (exec) {
                case VxmlAssign assign -> {
                    Object val = eval(assign.getExpr());
                    if (dialogScope.containsKey(assign.getName()) || !documentScope.containsKey(assign.getName())) {
                        dialogScope.put(assign.getName(), val != null ? val : "");
                    } else {
                        documentScope.put(assign.getName(), val != null ? val : "");
                    }
                }
                case VxmlVar var -> {
                    Object val = eval(var.getExpr());
                    dialogScope.put(var.getName(), val != null ? val : "");
                }
                case VxmlClear clear -> {
                    if (clear.getNamelist().isEmpty()) {
                        dialogScope.clear();
                        executedBlocks.clear();
                    } else {
                        for (String name : clear.getNamelist()) {
                            dialogScope.remove(name);
                        }
                    }
                }
                case VxmlGoto gotoNode -> {
                    if (onComplete != null) {
                        String target = (gotoNode.getNextItem() != null && !gotoNode.getNextItem().isBlank())
                                ? "nextitem:" + gotoNode.getNextItem()
                                : gotoNode.getNext();
                        onComplete.accept(FlowControl.gotoTarget(target));
                    }
                    return;
                }
                case VxmlExit _, VxmlDisconnect _ -> {
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.exit());
                    }
                    return;
                }
                case VxmlIf ifNode -> {
                    List<VxmlExecutable> branchExecs = resolveIfBranch(ifNode);
                    if (!branchExecs.isEmpty()) {
                        int nextIndex = i + 1;
                        executeExecutablesAsync(branchExecs, 0, branchFlow -> {
                            if (branchFlow.isExit() || branchFlow.isGoto()) {
                                if (onComplete != null) onComplete.accept(branchFlow);
                            } else {
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlPrompt prompt -> {
                    byte[] audio = renderPrompts(List.of(prompt));
                    if (audio.length > 0 && media != null) {
                        int nextIndex = i + 1;
                        setState(State.PLAYING_PROMPT);
                        emit(VxmlTraceEvent.Type.PROMPT_PLAY, Map.of("bytes", audio.length, "bargeIn", prompt.isBargeIn()));
                        media.playAudio(audio, prompt.isBargeIn(), () -> {
                            emit(VxmlTraceEvent.Type.PROMPT_END, Map.of("bytes", audio.length));
                            if (state != State.TERMINATED) {
                                setState(State.RUNNING);
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlAudio _, VxmlFilled _, VxmlNoInput _, VxmlNoMatch _, VxmlReprompt _, VxmlValue _ -> {
                    // other executables that don't execute directly here or are handled above
                }
            }
        }

        if (onComplete != null) {
            onComplete.accept(FlowControl.continueFlow());
        }
    }

    private List<VxmlExecutable> resolveIfBranch(VxmlIf ifNode) {
        if (VxmlExpressionEvaluator.evaluateCondition(ifNode.getCond(), dialogScope, documentScope, sessionScope)) {
            return ifNode.getThenExecutables();
        }
        for (VxmlElseIf elseIf : ifNode.getElseIfs()) {
            if (VxmlExpressionEvaluator.evaluateCondition(elseIf.getCond(), dialogScope, documentScope, sessionScope)) {
                return elseIf.getExecutables();
            }
        }
        return ifNode.getElseExecutables();
    }

    private byte[] renderPrompts(List<VxmlPrompt> prompts) {
        LOG.info("renderPrompts called with {} prompts", prompts != null ? prompts.size() : 0);
        if (prompts == null || prompts.isEmpty()) {
            return new byte[0];
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (VxmlPrompt prompt : prompts) {
            if (!VxmlExpressionEvaluator.evaluateCondition(prompt.getCond(), dialogScope, documentScope, sessionScope)) {
                continue;
            }

            renderPromptAsync(prompt, out);
        }
        byte[] result = out.toByteArray();
        LOG.info("renderPrompts returning {} bytes", result.length);
        return result;
    }

    private void renderPromptAsync(VxmlPrompt prompt, ByteArrayOutputStream out) {
        StringBuilder textBuffer = new StringBuilder();
        LOG.info("renderPromptAsync: processing {} content items", prompt.getContents().size());
        for (VxmlPromptContent content : prompt.getContents()) {
            LOG.info("Content type: {}", content.getClass().getSimpleName());
            switch (content) {
                case VxmlTextContent text -> {
                    LOG.info("Text content: '{}'", text.getText());
                    textBuffer.append(text.getText());
                }
                case VxmlValue value -> {
                    Object evaluated = eval(value.getExpr());
                    if (evaluated != null) {
                        textBuffer.append(evaluated);
                    }
                }
                case VxmlAudio audio -> {
                    LOG.info("Audio content, textBuffer has {} chars", textBuffer.length());
                    if (textBuffer.length() > 0 && ttsClient != null) {
                        String text = textBuffer.toString();
                        LOG.info("Synthesizing TTS for text: '{}'", text);
                        byte[] pcm = ttsClient.synthesize(text, null, null).block(Duration.ofSeconds(10));
                        LOG.info("TTS returned {} bytes", pcm != null ? pcm.length : 0);
                        if (pcm != null && pcm.length > 0) {
                            out.writeBytes(pcm);
                        }
                        textBuffer.setLength(0);
                    }
                    String src = audio.getSrc();
                    if (src == null && audio.getExpr() != null) {
                        Object evaluated = eval(audio.getExpr());
                        if (evaluated != null) src = evaluated.toString();
                    }
                    if (src != null && !src.isBlank()) {
                        try {
                            // shortcut: detect video by extension, upgrade to MIME check when adding more formats
                            if (src.endsWith(".3gp") || src.endsWith(".mp4") || src.endsWith(".webm")) {
                                handleVideoFile(src);
                            } else {
                                byte[] pcm = audioLoader.loadAudio(src);
                                if (pcm != null && pcm.length > 0) {
                                    out.writeBytes(pcm);
                                }
                            }
                        } catch (Exception e) {
                            LOG.warn("Failed loading prompt audio '{}' for Call-ID: {}", src, callId);
                        }
                    }
                }
            }
        }

        LOG.info("After loop, textBuffer has {} chars, ttsClient is {}", textBuffer.length(), ttsClient != null ? "present" : "null");
        if (textBuffer.length() > 0 && ttsClient != null) {
            String text = textBuffer.toString();
            LOG.info("Synthesizing TTS for remaining text: '{}'", text);
            byte[] pcm = ttsClient.synthesize(text, null, null).block(Duration.ofSeconds(10));
            LOG.info("TTS returned {} bytes", pcm != null ? pcm.length : 0);
            if (pcm != null && pcm.length > 0) {
                out.writeBytes(pcm);
            }
        }
    }

    private boolean isBargeInAllowed(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) return true;
        for (VxmlPrompt p : prompts) {
            if (!p.isBargeIn()) return false;
        }
        return true;
    }

    private long getPromptTimeout(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) return 5000L;
        return prompts.get(prompts.size() - 1).getTimeoutMs();
    }

    private void handleVideoFile(String src) {
        try {
            byte[] videoData = audioLoader.loadAudio(src);
            if (videoData != null && videoData.length > 0 && media != null) {
                String mimeType = "video/3gpp";
                if (src.endsWith(".webm")) {
                    mimeType = "video/webm";
                } else if (src.endsWith(".mp4")) {
                    mimeType = "video/mp4";
                }
                media.showVideo(videoData, mimeType);
            }
        } catch (Exception e) {
            LOG.warn("Failed loading video '{}' for Call-ID: {}", src, callId, e);
        }
    }

    private void startNoInputTimer(long timeoutMs) {
        cancelNoInputTimer();
        noInputTimer = scheduler.schedule(this::onNoInput, timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void cancelNoInputTimer() {
        if (noInputTimer != null) {
            noInputTimer.cancel(false);
            noInputTimer = null;
        }
    }

    private Object eval(String expr) {
        return VxmlExpressionEvaluator.evaluate(expr, dialogScope, documentScope, sessionScope);
    }

    public synchronized void terminate() {
        if (!terminated.compareAndSet(false, true)) {
            return;
        }
        setState(State.TERMINATED);
        emit(VxmlTraceEvent.Type.SESSION_TERMINATED, Map.of());
        cancelNoInputTimer();
        cancelRecordingTimer();

        if (media != null) {
            media.stopAudio();
            if (media.isRecording()) {
                media.stopRecording();
            }
        }
        if (onDialogComplete != null) {
            try {
                onDialogComplete.run();
            } catch (Throwable t) {
                LOG.error("Error executing onDialogComplete callback for Call-ID: {}", callId, t);
            }
        }
        LOG.info("VxmlSession terminated for Call-ID: {}", callId);
    }

    @Override
    public VxmlMedia getMedia() {
        return media;
    }

    @Override
    public void setMedia(VxmlMedia media) {
        this.media = media != null ? media : VxmlMedia.noop();
        this.media.setDtmfListener(this::onDtmf);
        this.media.setAudioInputListener(this::onAudioInput);
    }

    public Runnable getOnDialogComplete() {
        return onDialogComplete;
    }

    public VxmlOutputSink getOutputSink() {
        if (media instanceof VxmlOutputSink sink) {
            return sink;
        }
        return new VxmlOutputSink() {
            @Override
            public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) {
                media.playAudio(pcmAudio, bargeIn, onFinished);
            }

            @Override
            public void stopAudio() {
                media.stopAudio();
            }

            @Override
            public boolean isAudioPlaying() {
                return media.isAudioPlaying();
            }

            @Override
            public boolean isBargeInAllowed() {
                return media.isBargeInAllowed();
            }

            @Override
            public void onDialogComplete() {
                if (onDialogComplete != null) {
                    onDialogComplete.run();
                }
            }
        };
    }

    @Override
    public State getState() {
        return state;
    }

    @Override
    public Map<String, Object> getDocumentScope() {
        return Collections.unmodifiableMap(documentScope);
    }

    @Override
    public Map<String, Object> getDialogScope() {
        return Collections.unmodifiableMap(dialogScope);
    }

    @Override
    public Map<String, Object> getSessionScope() {
        return Collections.unmodifiableMap(sessionScope);
    }

    @Override
    public void setSessionVariable(String name, Object value) {
        if (value != null) {
            sessionScope.put(name, value);
        } else {
            sessionScope.remove(name);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String callId;
        private VxmlDocument document;
        private String documentUri;
        private VxmlDocumentLoader documentLoader;
        private VxmlAudioLoader audioLoader;
        private TtsClient ttsClient;
        private AsrClient asrClient;
        private VxmlMedia media;
        private Runnable onDialogComplete;

        public Builder callId(String callId) {
            this.callId = callId;
            return this;
        }

        public Builder document(VxmlDocument document) {
            this.document = document;
            return this;
        }

        public Builder documentUri(String documentUri) {
            this.documentUri = documentUri;
            return this;
        }

        public Builder documentLoader(VxmlDocumentLoader documentLoader) {
            this.documentLoader = documentLoader;
            return this;
        }

        public Builder audioLoader(VxmlAudioLoader audioLoader) {
            this.audioLoader = audioLoader;
            return this;
        }

        public Builder ttsClient(TtsClient ttsClient) {
            this.ttsClient = ttsClient;
            return this;
        }

        public Builder asrClient(AsrClient asrClient) {
            this.asrClient = asrClient;
            return this;
        }

        public Builder media(VxmlMedia media) {
            this.media = media;
            return this;
        }

        public Builder onDialogComplete(Runnable onDialogComplete) {
            this.onDialogComplete = onDialogComplete;
            return this;
        }

        public VxmlSession build() {
            return new VxmlSession(callId, document, documentUri, documentLoader, audioLoader, ttsClient, asrClient, media, onDialogComplete);
        }
    }

    private static class FlowControl {
        private final boolean isExit;
        private final String gotoTarget;

        private FlowControl(boolean isExit, String gotoTarget) {
            this.isExit = isExit;
            this.gotoTarget = gotoTarget;
        }

        static FlowControl continueFlow() {
            return new FlowControl(false, null);
        }

        static FlowControl exit() {
            return new FlowControl(true, null);
        }

        static FlowControl gotoTarget(String target) {
            return new FlowControl(false, target);
        }

        boolean isExit() {
            return isExit;
        }

        boolean isGoto() {
            return gotoTarget != null;
        }

        String getGotoTarget() {
            return gotoTarget;
        }
    }
}
