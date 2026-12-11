package net.pilgrim.vxml.runtime;

import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.grammar.VxmlGrammarMatcher;
import net.pilgrim.vxml.loader.DefaultVxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.DefaultSpeakerVerificationClient;
import net.pilgrim.vxml.speech.SpeakerVerificationClient;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Orchestrates VoiceXML 2.0, 2.1, and 3.0 dialog execution for a SIP Call-ID.
 * Delegates scoping ({@link VxmlScopeManager}), reactive prompt rendering ({@link VxmlPromptRenderer}),
 * executable content ({@link VxmlExecutableRunner}), event resolution ({@link VxmlEventDispatcher}),
 * VoiceXML 3.0 DFP statecharts ({@link VxmlDfpFlowController}), input/grammar recognition
 * ({@link VxmlInputProcessor}), interactive items ({@link VxmlItemCoordinator}), and timers/disposables
 * ({@link VxmlLifecycleResources}) to focused collaborators.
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
        VERIFYING_SPEAKER,
        WAITING_FOR_EVENT,
        TERMINATED
    }

    private final String callId;
    private final Clock clock;
    private final ScheduledExecutorService scheduler;
    private volatile VxmlTraceListener traceListener;
    private final VxmlDocumentLoader documentLoader;
    private volatile VxmlTransferHandler transferHandler;
    private volatile SpeakerVerificationClient speakerVerificationClient;
    private volatile VxmlMedia media;
    private final Runnable onDialogComplete;

    private final AtomicBoolean terminated = new AtomicBoolean(false);
    private final VxmlScopeManager scopes = new VxmlScopeManager();
    private final VxmlLifecycleResources resources;
    private final VxmlPromptRenderer promptRenderer;
    private final VxmlEventDispatcher eventDispatcher;
    private final VxmlDfpFlowController dfpController;
    private final VxmlExecutableRunner executableRunner;
    private final VxmlItemCoordinator itemCoordinator;
    private final VxmlInputProcessor inputProcessor;

    private VxmlDocument currentDoc;
    private String currentDocUri;
    private VxmlForm currentForm;
    private VxmlField activeField;
    private List<VxmlPromptRenderer.PromptMark> activePromptMarks = List.of();
    private long activePromptStartMs;
    private String returnedEvent;
    private String returnedMessage;
    private volatile State state = State.READY;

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
        VxmlAudioLoader effectiveAudioLoader = audioLoader != null ? audioLoader : new DefaultVxmlAudioLoader();
        TtsClient effectiveTtsClient = ttsClient != null ? ttsClient : new net.pilgrim.vxml.speech.DefaultTtsClient();
        AsrClient effectiveAsrClient = asrClient != null ? asrClient : new net.pilgrim.vxml.speech.DefaultAsrClient();
        this.transferHandler = VxmlTransferHandler.DEFAULT;
        this.speakerVerificationClient = new DefaultSpeakerVerificationClient();
        this.media = media != null ? media : VxmlMedia.noop();
        this.onDialogComplete = onDialogComplete;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.scheduler = scheduler != null ? scheduler : TIMER_SCHEDULER;
        this.traceListener = traceListener != null ? traceListener : VxmlTraceListener.NOOP;

        this.resources = new VxmlLifecycleResources(this.scheduler, this.terminated);
        this.promptRenderer = new VxmlPromptRenderer(
                this.callId, this.scopes, effectiveAudioLoader, effectiveTtsClient, () -> this.media);
        this.eventDispatcher = new VxmlEventDispatcher(this.scopes);
        this.dfpController = new VxmlDfpFlowController(new DfpHost(), this.scopes);
        this.executableRunner = new VxmlExecutableRunner(new ExecutableHost(), this.scopes, this.documentLoader, this.dfpController);
        this.itemCoordinator = new VxmlItemCoordinator(
                new ItemHost(), this, this.scopes, this.promptRenderer, this.resources,
                this.documentLoader, effectiveAudioLoader, effectiveTtsClient, effectiveAsrClient);
        this.inputProcessor = new VxmlInputProcessor(
                new InputHost(), this.scopes, this.documentLoader,
                new VxmlGrammarMatcher(effectiveAudioLoader), effectiveAsrClient);

        attachMediaListeners();
    }

    public VxmlSession(String callId, VxmlDocument initialDoc, String initialDocUri,
                       VxmlDocumentLoader documentLoader, VxmlAudioLoader audioLoader,
                       TtsClient ttsClient, AsrClient asrClient, VxmlMedia media, Runnable onDialogComplete) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, asrClient, media, onDialogComplete, null, null, null);
    }

    public VxmlSession(String callId, VxmlDocument initialDoc, String initialDocUri,
                       VxmlDocumentLoader documentLoader, VxmlAudioLoader audioLoader,
                       TtsClient ttsClient, VxmlMedia media, Runnable onDialogComplete) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null, media, onDialogComplete);
    }

    public VxmlSession(String callId, VxmlDocument initialDoc, String initialDocUri,
                       VxmlDocumentLoader documentLoader, VxmlAudioLoader audioLoader,
                       TtsClient ttsClient, VxmlMedia media) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null, media, null);
    }

    public VxmlSession(String callId, VxmlDocument initialDoc, String initialDocUri,
                       VxmlDocumentLoader documentLoader, VxmlAudioLoader audioLoader,
                       TtsClient ttsClient, VxmlOutputSink outputSink) {
        this(callId, initialDoc, initialDocUri, documentLoader, audioLoader, ttsClient, null,
                outputSink, outputSink != null ? outputSink::onDialogComplete : null);
    }

    private void attachMediaListeners() {
        if (this.media != null) {
            this.media.setDtmfListener(this::onDtmf);
            this.media.setAudioInputListener(this::onAudioInput);
        }
    }

    public void setTraceListener(VxmlTraceListener traceListener) {
        this.traceListener = traceListener != null ? traceListener : VxmlTraceListener.NOOP;
    }

    public void setTransferHandler(VxmlTransferHandler transferHandler) {
        this.transferHandler = transferHandler != null ? transferHandler : VxmlTransferHandler.DEFAULT;
    }

    public void setSpeakerVerificationClient(SpeakerVerificationClient client) {
        this.speakerVerificationClient = client != null ? client : new DefaultSpeakerVerificationClient();
    }

    public Map<String, Object> getExitVariables() { return Collections.unmodifiableMap(scopes.exitVariables()); }
    public String getReturnedEvent() { return returnedEvent; }
    public String getReturnedMessage() { return returnedMessage; }
    public VxmlState getCurrentFlowState() { return dfpController.getCurrentFlowState(); }
    public StateMachineSession getFlowStateMachine() { return dfpController.getFlowStateMachine(); }
    public String getProperty(String name) { return scopes.getProperty(name, activeField); }

    private void setState(State newState) {
        State previous = this.state;
        if (previous != newState) {
            this.state = newState;
            emit(VxmlTraceEvent.Type.STATE_CHANGE, Map.of("from", previous.name(), "to", newState.name()));
        }
    }

    private void emit(VxmlTraceEvent.Type type, Map<String, Object> attributes) {
        VxmlTraceListener listener = this.traceListener;
        if (listener == null || listener == VxmlTraceListener.NOOP) return;
        try {
            listener.onEvent(new VxmlTraceEvent(clock.instant(), callId, type, attributes));
        } catch (Throwable t) {
            LOG.warn("Error in VxmlTraceListener for Call-ID {}: {}", callId, t.getMessage());
        }
    }

    public synchronized void start() {
        if (state != State.READY) return;
        emit(VxmlTraceEvent.Type.SESSION_START, Map.of(
                "uri", currentDocUri != null ? currentDocUri : "",
                "version", currentDoc.getVersion(),
                "profile", currentDoc.getProfile().name()));
        setState(State.RUNNING);
        LOG.info("Starting VxmlSession (v{}, profile={}) for Call-ID: {}",
                currentDoc.getVersion(), currentDoc.getProfile(), callId);

        if (!initDocumentScope(currentDoc)) return;

        if (!currentDoc.getStates().isEmpty()
                && (currentDoc.getForms().isEmpty() || currentDoc.getInitialState() != null)) {
            Optional<VxmlState> initialState = currentDoc.getFirstState();
            if (initialState.isPresent()) {
                dfpController.start(currentDoc, initialState.get());
                return;
            }
        }

        Optional<VxmlForm> initialForm = currentDoc.getFirstForm();
        if (initialForm.isEmpty()) {
            LOG.warn("No form or state found in VoiceXML document for Call-ID: {}. Terminating.", callId);
            terminate();
            return;
        }
        transitionToForm(initialForm.get());
        runFia();
    }

    private boolean initDocumentScope(VxmlDocument doc) {
        scopes.initDocumentPropertiesAndVars(doc);
        for (VxmlScript script : doc.getScripts()) {
            if (!executableRunner.executeScriptElement(script, scopes.documentScope())) return false;
        }
        for (VxmlData data : doc.getDataElements()) {
            if (!executableRunner.executeDataElement(data, scopes.documentScope())) return false;
        }
        return state != State.TERMINATED;
    }

    private void transitionToForm(VxmlForm form) {
        this.currentForm = form;
        this.dfpController.clearFlowState();
        this.activeField = null;
        this.itemCoordinator.clearActiveItems();
        this.inputProcessor.clearDtmfBuffer();
        scopes.resetForForm(form);
        LOG.debug("Transitioned to form '{}' for Call-ID: {}", form.getId(), callId);
        emit(VxmlTraceEvent.Type.FORM_ENTER, Map.of("formId", form.getId() != null ? form.getId() : ""));
    }

    public boolean sendEvent(String eventName, Object eventData) {
        return dfpController.sendEvent(eventName, eventData);
    }

    public synchronized void runFia() {
        if (state == State.TERMINATED) return;
        setState(State.RUNNING);

        while (state == State.RUNNING) {
            VxmlFormItem nextItem = selectNextItem();
            if (nextItem == null) {
                LOG.info("No more form items to execute in form '{}' for Call-ID: {}. Dialog complete.",
                        currentForm != null ? currentForm.getId() : "null", callId);
                terminate();
                return;
            }
            switch (nextItem) {
                case VxmlBlock block -> {
                    scopes.executedBlocks().add(getItemKey(block));
                    executableRunner.executeAsync(block.getExecutables(), 0, this::handleFlowControl);
                    return;
                }
                case VxmlData data -> {
                    scopes.executedBlocks().add(getItemKey(data));
                    if (!executableRunner.executeDataElement(data, scopes.dialogScope())) return;
                }
                case VxmlScript script -> {
                    scopes.executedBlocks().add(getItemKey(script));
                    if (!executableRunner.executeScriptElement(script, scopes.dialogScope())) return;
                }
                case VxmlField field -> { enterField(field); return; }
                case VxmlRecord record -> { itemCoordinator.enterRecord(record); return; }
                case VxmlSubdialog subdialog -> { itemCoordinator.enterSubdialog(subdialog); return; }
                case VxmlTransfer transfer -> { itemCoordinator.enterTransfer(transfer); return; }
                case VxmlSpeaker speaker -> { itemCoordinator.enterSpeaker(speaker); return; }
                case VxmlVar _ -> {}
            }
        }
    }

    private void enterField(VxmlField field) {
        activeField = field;
        itemCoordinator.clearNonFieldItems();
        inputProcessor.resetBuffers();

        boolean bargeIn = VxmlPromptRenderer.isBargeInAllowed(field.getPrompts());
        long timeoutMs = promptRenderer.getPromptTimeout(field.getPrompts(), activeField);

        renderPromptAsync(promptRenderer.renderPrompts(field.getPrompts()), rendered -> {
            if (activeField != field) return;
            emit(VxmlTraceEvent.Type.FIELD_ENTER, Map.of(
                    "field", field.getName() != null ? field.getName() : "",
                    "timeoutMs", timeoutMs,
                    "bargeIn", bargeIn));
            setState(State.WAITING_FOR_INPUT);
            resources.scheduleNoInput(this::onNoInput, timeoutMs);

            if (rendered.audio().length > 0 && media != null) {
                playPromptWithMarks(rendered, bargeIn, () -> {});
            } else if (!rendered.marks().isEmpty()) {
                recordReachedMark(rendered.marks().get(rendered.marks().size() - 1));
            }
        });
    }

    private VxmlFormItem selectNextItem() {
        if (currentForm == null) return null;
        for (VxmlFormItem item : currentForm.getItems()) {
            switch (item) {
                case VxmlVar _ -> { continue; }
                case VxmlBlock b -> { if (!scopes.executedBlocks().contains(getItemKey(b)) && scopes.evalCondition(b.getCond())) return b; }
                case VxmlData d -> { if (!scopes.executedBlocks().contains(getItemKey(d)) && scopes.evalCondition(d.getCond())) return d; }
                case VxmlScript s -> { if (!scopes.executedBlocks().contains(getItemKey(s))) return s; }
                case VxmlField f -> { if (!scopes.dialogScope().containsKey(f.getName()) && scopes.evalCondition(f.getCond())) return f; }
                case VxmlRecord r -> { if (!scopes.dialogScope().containsKey(r.getName()) && scopes.evalCondition(r.getCond())) return r; }
                case VxmlSubdialog sd -> { if (!scopes.dialogScope().containsKey(sd.getName()) && scopes.evalCondition(sd.getCond())) return sd; }
                case VxmlTransfer t -> { if (!scopes.dialogScope().containsKey(t.getName()) && scopes.evalCondition(t.getCond())) return t; }
                case VxmlSpeaker sp -> { if (!scopes.dialogScope().containsKey(sp.getName()) && scopes.evalCondition(sp.getCond())) return sp; }
            }
        }
        return null;
    }

    private String getItemKey(VxmlFormItem item) {
        return (currentForm != null ? currentForm.getId() : "") + ":" + item.getName() + ":" + System.identityHashCode(item);
    }

    private void handleFlowControl(VxmlExecutableRunner.FlowControl control) {
        handleFlowControl(control, null);
    }

    private void handleFlowControl(VxmlExecutableRunner.FlowControl control, Runnable onContinue) {
        if (control.isExit() || control.isReturn()) {
            terminate();
        } else if (control.isGoto()) {
            handleGoto(control.getGotoTarget());
        } else if (!control.isEventHandled()) {
            if (onContinue != null) onContinue.run();
            else runFia();
        }
    }

    @Override public synchronized void onDtmf(char digit) { inputProcessor.onDtmf(digit); }
    @Override public synchronized void onSpeech(String utterance) { inputProcessor.onSpeech(utterance); }
    @Override public void onAudioInput(byte[] pcmAudio) { inputProcessor.onAudioInput(pcmAudio, this, this::onSpeech); }
    public void onSpeakerCaptureComplete() { itemCoordinator.onSpeakerCaptureComplete(); }
    public void onRecordFinished(Character termChar) { itemCoordinator.onRecordFinished(termChar); }

    private void handleNoMatch() {
        if (throwEvent("nomatch", "No grammar matched input")) return;
        if (activeField != null && activeField.getNoMatch() != null) {
            executableRunner.executeAsync(activeField.getNoMatch().getExecutables(), 0, this::handleFlowControl);
            return;
        }
        runFia();
    }

    private void onNoInput() {
        synchronized (this) {
            if (state == State.TERMINATED || activeField == null) return;
            LOG.info("No-input timeout reached for field '{}' (Call-ID: {})", activeField.getName(), callId);
            emit(VxmlTraceEvent.Type.NO_INPUT, Map.of("field", activeField.getName() != null ? activeField.getName() : ""));
            if (throwEvent("noinput", "No input timeout")) return;
            if (activeField.getNoInput() != null) {
                executableRunner.executeAsync(activeField.getNoInput().getExecutables(), 0, this::handleFlowControl);
                return;
            }
            runFia();
        }
    }

    public synchronized boolean throwEvent(String eventName, String message) {
        if (state == State.TERMINATED || eventName == null || eventName.isBlank()) return false;
        String cleanEvent = eventName.trim();
        int count = scopes.incrementEventCount(cleanEvent);
        scopes.dialogScope().put("_event", cleanEvent);
        scopes.dialogScope().put("_message", message != null ? message : "");

        emit(VxmlTraceEvent.Type.EVENT_THROWN, Map.of(
                "event", cleanEvent, "message", message != null ? message : "", "count", count));

        if (dfpController.getCurrentFlowState() != null && sendEvent(cleanEvent, message)) return true;

        VxmlCatch matched = eventDispatcher.findBestCatch(
                cleanEvent, count, activeField, itemCoordinator.getActiveRecord(),
                itemCoordinator.getActiveTransfer(), itemCoordinator.getActiveSubdialog(),
                itemCoordinator.getActiveSpeaker(), currentForm, currentDoc);
        if (matched == null) return false;

        emit(VxmlTraceEvent.Type.EVENT_CAUGHT, Map.of("event", cleanEvent, "count", count));
        executableRunner.executeAsync(matched.getExecutables(), 0, control ->
                handleFlowControl(control, () -> {
                    if (state != State.TERMINATED) {
                        if (dfpController.getCurrentFlowState() != null) setState(State.WAITING_FOR_EVENT);
                        else runFia();
                    }
                }));
        return true;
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
            handleGotoNextItem(target.substring("nextitem:".length()));
            return;
        }
        if (target.startsWith("#")) {
            Optional<VxmlForm> nextForm = currentDoc.findForm(target);
            if (nextForm.isPresent()) {
                transitionToForm(nextForm.get());
                runFia();
            } else {
                Optional<VxmlState> nextState = currentDoc.findState(target);
                if (nextState.isPresent()) dfpController.start(currentDoc, nextState.get());
                else {
                    LOG.warn("Target form/state '{}' not found in current document for Call-ID: {}", target, callId);
                    terminate();
                }
            }
            return;
        }

        String[] parts = target.split("#", 2);
        String formId = parts.length > 1 ? "#" + parts[1] : null;
        String resolvedUri = documentLoader.resolveUri(currentDocUri, parts[0]);
        try {
            VxmlDocument newDoc = documentLoader.loadDocument(resolvedUri);
            this.currentDoc = newDoc;
            this.currentDocUri = resolvedUri;
            if (!initDocumentScope(newDoc)) return;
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
            if (!throwEvent("error.badfetch", e.getMessage())) terminate();
        }
    }

    private void handleGotoNextItem(String itemName) {
        if (currentForm != null) {
            for (VxmlFormItem item : currentForm.getItems()) {
                if (itemName.equals(item.getName())) {
                    switch (item) {
                        case VxmlBlock b -> {
                            scopes.executedBlocks().add(getItemKey(b));
                            executableRunner.executeAsync(b.getExecutables(), 0, this::handleFlowControl);
                            return;
                        }
                        case VxmlField f -> { enterField(f); return; }
                        case VxmlRecord r -> { itemCoordinator.enterRecord(r); return; }
                        case VxmlSubdialog sd -> { itemCoordinator.enterSubdialog(sd); return; }
                        case VxmlTransfer t -> { itemCoordinator.enterTransfer(t); return; }
                        case VxmlSpeaker sp -> { itemCoordinator.enterSpeaker(sp); return; }
                        default -> {}
                    }
                }
            }
        }
        runFia();
    }

    private void renderPromptAsync(Mono<VxmlPromptRenderer.RenderedPrompt> renderMono,
                                   Consumer<VxmlPromptRenderer.RenderedPrompt> onRendered) {
        resources.subscribeTracked(
                renderMono,
                rendered -> {
                    synchronized (this) {
                        if (state == State.TERMINATED) return;
                        onRendered.accept(rendered != null ? rendered : VxmlPromptRenderer.RenderedPrompt.EMPTY);
                    }
                },
                err -> {
                    LOG.warn("Prompt rendering failed for Call-ID {}: {}", callId, err.getMessage());
                    synchronized (this) {
                        if (state != State.TERMINATED) onRendered.accept(VxmlPromptRenderer.RenderedPrompt.EMPTY);
                    }
                }
        );
    }

    private void playPromptWithMarks(VxmlPromptRenderer.RenderedPrompt rendered, boolean bargeIn, Runnable onFinished) {
        byte[] audio = rendered.audio();
        this.activePromptMarks = rendered.marks();
        this.activePromptStartMs = clock.millis();
        emit(VxmlTraceEvent.Type.PROMPT_PLAY, Map.of("bytes", audio.length, "bargeIn", bargeIn));
        media.playAudio(audio, bargeIn, () -> {
            emit(VxmlTraceEvent.Type.PROMPT_END, Map.of("bytes", audio.length));
            if (!activePromptMarks.isEmpty()) {
                recordReachedMark(activePromptMarks.get(activePromptMarks.size() - 1));
                activePromptMarks = List.of();
            }
            if (onFinished != null) onFinished.run();
        });
    }

    private void captureMarkOnBargeIn() {
        if (activePromptMarks == null || activePromptMarks.isEmpty()) return;
        long elapsedMs = Math.max(0L, clock.millis() - activePromptStartMs);
        VxmlPromptRenderer.PromptMark reached = activePromptMarks.get(0);
        for (VxmlPromptRenderer.PromptMark m : activePromptMarks) {
            if (m.offsetMs() <= elapsedMs) reached = m;
        }
        recordReachedMark(reached);
        activePromptMarks = List.of();
    }

    private void recordReachedMark(VxmlPromptRenderer.PromptMark mark) {
        scopes.lastResult().put("markname", mark.name());
        scopes.lastResult().put("marktime", mark.offsetMs());
        emit(VxmlTraceEvent.Type.MARK_REACHED, Map.of("name", mark.name(), "timeMs", mark.offsetMs()));
    }

    @Override
    public void terminate() {
        if (!terminated.compareAndSet(false, true)) return;
        VxmlSession subdialogToTerminate;
        VxmlMedia mediaToStop;
        synchronized (this) {
            setState(State.TERMINATED);
            emit(VxmlTraceEvent.Type.SESSION_TERMINATED, Map.of());
            resources.cancelAll();
            dfpController.terminate();
            subdialogToTerminate = itemCoordinator.detachSubdialogForTermination();
            mediaToStop = media;
        }
        if (subdialogToTerminate != null) subdialogToTerminate.terminate();
        if (mediaToStop != null) {
            mediaToStop.stopAudio();
            if (mediaToStop.isRecording()) mediaToStop.stopRecording();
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

    // --- Collaborator Host Bridges ---

    private final class DfpHost implements VxmlDfpFlowController.Host {
        @Override public String getCallId() { return callId; }
        @Override public State getState() { return state; }
        @Override public void setState(State s) { VxmlSession.this.setState(s); }
        @Override public void emit(VxmlTraceEvent.Type t, Map<String, Object> a) { VxmlSession.this.emit(t, a); }
        @Override public void executeExecutablesAsync(List<VxmlExecutable> e, int i, Consumer<VxmlExecutableRunner.FlowControl> cb) {
            executableRunner.executeAsync(e, i, cb);
        }
        @Override public void handleGoto(String target) { VxmlSession.this.handleGoto(target); }
        @Override public void transitionToFormAndRun(VxmlForm f) { transitionToForm(f); runFia(); }
        @Override public void terminate() { VxmlSession.this.terminate(); }
    }

    private final class ExecutableHost implements VxmlExecutableRunner.Host {
        @Override public String getCallId() { return callId; }
        @Override public String getCurrentDocUri() { return currentDocUri; }
        @Override public State getState() { return state; }
        @Override public VxmlMedia getMedia() { return media; }
        @Override public void setState(State s) { VxmlSession.this.setState(s); }
        @Override public void emit(VxmlTraceEvent.Type t, Map<String, Object> a) { VxmlSession.this.emit(t, a); }
        @Override public boolean throwEvent(String n, String m) { return VxmlSession.this.throwEvent(n, m); }
        @Override public void setReturnInfo(String ev, String msg) { returnedEvent = ev; returnedMessage = msg; }
        @Override public void scheduleDelayedEvent(String id, String ev, long ms) { resources.scheduleDelayedSend(id, ms, () -> throwEvent(ev, "")); }
        @Override public void cancelDelayedEvent(String id) { resources.cancelDelayedSend(id); }
        @Override public void renderAndPlayPrompts(List<VxmlPrompt> p, boolean bargeIn, Runnable onFinished) {
            renderPromptAsync(promptRenderer.renderPrompts(p), rendered -> {
                if (rendered.audio().length > 0 && media != null) {
                    VxmlSession.this.setState(State.PLAYING_PROMPT);
                    playPromptWithMarks(rendered, bargeIn, onFinished);
                } else {
                    if (!rendered.marks().isEmpty()) recordReachedMark(rendered.marks().get(rendered.marks().size() - 1));
                    if (onFinished != null) onFinished.run();
                }
            });
        }
        @Override public void renderAndPlaySingleContent(VxmlPromptContent c, boolean bargeIn, Runnable onFinished) {
            renderPromptAsync(promptRenderer.renderSingleContent(c), rendered -> {
                if (rendered.audio().length > 0 && media != null) {
                    VxmlSession.this.setState(State.PLAYING_PROMPT);
                    playPromptWithMarks(rendered, bargeIn, onFinished);
                } else if (onFinished != null) {
                    onFinished.run();
                }
            });
        }
        @Override public void terminate() { VxmlSession.this.terminate(); }
    }

    private final class ItemHost implements VxmlItemCoordinator.Host {
        @Override public String getCallId() { return callId; }
        @Override public VxmlDocument getCurrentDoc() { return currentDoc; }
        @Override public String getCurrentDocUri() { return currentDocUri; }
        @Override public State getState() { return state; }
        @Override public void setState(State s) { VxmlSession.this.setState(s); }
        @Override public VxmlMedia getMedia() { return media; }
        @Override public Clock getClock() { return clock; }
        @Override public ScheduledExecutorService getScheduler() { return scheduler; }
        @Override public VxmlTraceListener getTraceListener() { return traceListener; }
        @Override public VxmlTransferHandler getTransferHandler() { return transferHandler; }
        @Override public SpeakerVerificationClient getSpeakerVerificationClient() { return speakerVerificationClient; }
        @Override public void clearActiveField() { activeField = null; }
        @Override public void reattachMediaListeners() { attachMediaListeners(); }
        @Override public void emit(VxmlTraceEvent.Type t, Map<String, Object> a) { VxmlSession.this.emit(t, a); }
        @Override public boolean throwEvent(String n, String m) { return VxmlSession.this.throwEvent(n, m); }
        @Override public void executeFilled(List<VxmlExecutable> execs, Runnable onContinue) {
            executableRunner.executeAsync(execs, 0, c -> handleFlowControl(c, onContinue));
        }
        @Override public void renderPromptAsync(Mono<VxmlPromptRenderer.RenderedPrompt> m, Consumer<VxmlPromptRenderer.RenderedPrompt> cb) {
            VxmlSession.this.renderPromptAsync(m, cb);
        }
        @Override public void playPromptWithMarks(VxmlPromptRenderer.RenderedPrompt r, boolean b, Runnable f) {
            VxmlSession.this.playPromptWithMarks(r, b, f);
        }
        @Override public void runFia() { VxmlSession.this.runFia(); }
        @Override public void terminate() { VxmlSession.this.terminate(); }
    }

    private final class InputHost implements VxmlInputProcessor.Host {
        @Override public String getCallId() { return callId; }
        @Override public String getCurrentDocUri() { return currentDocUri; }
        @Override public State getState() { return state; }
        @Override public VxmlMedia getMedia() { return media; }
        @Override public VxmlField getActiveField() { return activeField; }
        @Override public void clearActiveField() { activeField = null; }
        @Override public VxmlRecord getActiveRecord() { return itemCoordinator.getActiveRecord(); }
        @Override public VxmlSpeaker getActiveSpeaker() { return itemCoordinator.getActiveSpeaker(); }
        @Override public VxmlSession getActiveSubdialogSession() { return itemCoordinator.getActiveSubdialogSession(); }
        @Override public boolean isDfpActive() { return dfpController.getCurrentFlowState() != null; }
        @Override public boolean sendDfpEvent(String n, Object d) { return sendEvent(n, d); }
        @Override public void emit(VxmlTraceEvent.Type t, Map<String, Object> a) { VxmlSession.this.emit(t, a); }
        @Override public void captureMarkOnBargeIn() { VxmlSession.this.captureMarkOnBargeIn(); }
        @Override public void beginRecording(VxmlRecord r) { itemCoordinator.beginRecording(r); }
        @Override public void finishRecording(Character c) { itemCoordinator.onRecordFinished(c); }
        @Override public void completeSpeakerCapture() { itemCoordinator.onSpeakerCaptureComplete(); }
        @Override public void appendSpeakerAudio(byte[] pcm) { itemCoordinator.appendSpeakerAudio(pcm); }
        @Override public void handleGoto(String t) { VxmlSession.this.handleGoto(t); }
        @Override public void executeFilled(List<VxmlExecutable> execs, Runnable onContinue) {
            executableRunner.executeAsync(execs, 0, c -> handleFlowControl(c, onContinue));
        }
        @Override public void handleNoMatch() { VxmlSession.this.handleNoMatch(); }
        @Override public void runFia() { VxmlSession.this.runFia(); }
        @Override public void scheduleNoInput(long ms) { resources.scheduleNoInput(VxmlSession.this::onNoInput, ms); }
        @Override public void cancelNoInput() { resources.cancelNoInput(); }
        @Override public <T> void subscribeTracked(Mono<T> m, Consumer<T> n, Consumer<Throwable> e) {
            resources.subscribeTracked(m, n, e);
        }
    }

    // --- Accessors & Builder ---

    @Override public VxmlMedia getMedia() { return media; }
    @Override public void setMedia(VxmlMedia media) { this.media = media != null ? media : VxmlMedia.noop(); attachMediaListeners(); }
    public Runnable getOnDialogComplete() { return onDialogComplete; }

    public VxmlOutputSink getOutputSink() {
        if (media instanceof VxmlOutputSink sink) return sink;
        return new VxmlOutputSink() {
            @Override public void playAudio(byte[] pcmAudio, boolean bargeIn, Runnable onFinished) { media.playAudio(pcmAudio, bargeIn, onFinished); }
            @Override public void stopAudio() { media.stopAudio(); }
            @Override public boolean isAudioPlaying() { return media.isAudioPlaying(); }
            @Override public boolean isBargeInAllowed() { return media.isBargeInAllowed(); }
            @Override public void onDialogComplete() { if (onDialogComplete != null) onDialogComplete.run(); }
        };
    }

    @Override public State getState() { return state; }
    @Override public Map<String, Object> getDocumentScope() { return Collections.unmodifiableMap(scopes.documentScope()); }
    @Override public Map<String, Object> getDialogScope() { return Collections.unmodifiableMap(scopes.dialogScope()); }
    @Override public Map<String, Object> getSessionScope() { return Collections.unmodifiableMap(scopes.sessionScope()); }
    @Override public void setSessionVariable(String name, Object value) { scopes.setSessionVariable(name, value); }

    public static Builder builder() { return new Builder(); }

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
        private Clock clock;
        private ScheduledExecutorService scheduler;
        private VxmlTraceListener traceListener;
        private VxmlTransferHandler transferHandler;
        private SpeakerVerificationClient speakerVerificationClient;

        public Builder callId(String callId) { this.callId = callId; return this; }
        public Builder document(VxmlDocument document) { this.document = document; return this; }
        public Builder documentUri(String documentUri) { this.documentUri = documentUri; return this; }
        public Builder documentLoader(VxmlDocumentLoader documentLoader) { this.documentLoader = documentLoader; return this; }
        public Builder audioLoader(VxmlAudioLoader audioLoader) { this.audioLoader = audioLoader; return this; }
        public Builder ttsClient(TtsClient ttsClient) { this.ttsClient = ttsClient; return this; }
        public Builder asrClient(AsrClient asrClient) { this.asrClient = asrClient; return this; }
        public Builder media(VxmlMedia media) { this.media = media; return this; }
        public Builder onDialogComplete(Runnable onDialogComplete) { this.onDialogComplete = onDialogComplete; return this; }
        public Builder clock(Clock clock) { this.clock = clock; return this; }
        public Builder scheduler(ScheduledExecutorService scheduler) { this.scheduler = scheduler; return this; }
        public Builder traceListener(VxmlTraceListener traceListener) { this.traceListener = traceListener; return this; }
        public Builder transferHandler(VxmlTransferHandler transferHandler) { this.transferHandler = transferHandler; return this; }
        public Builder speakerVerificationClient(SpeakerVerificationClient speakerVerificationClient) {
            this.speakerVerificationClient = speakerVerificationClient;
            return this;
        }

        public VxmlSession build() {
            VxmlSession session = new VxmlSession(callId, document, documentUri, documentLoader,
                    audioLoader, ttsClient, asrClient, media, onDialogComplete, clock, scheduler, traceListener);
            if (transferHandler != null) session.setTransferHandler(transferHandler);
            if (speakerVerificationClient != null) session.setSpeakerVerificationClient(speakerVerificationClient);
            return session;
        }
    }
}
