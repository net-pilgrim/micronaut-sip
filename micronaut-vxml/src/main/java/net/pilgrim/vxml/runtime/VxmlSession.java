package net.pilgrim.vxml.runtime;

import net.pilgrim.statemachine.action.Action;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.model.StateDefinition;
import net.pilgrim.statemachine.model.StateMachineDefinition;
import net.pilgrim.statemachine.model.Transition;
import net.pilgrim.statemachine.runtime.StateMachineListener;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.eval.VxmlExpressionEvaluator;
import net.pilgrim.vxml.grammar.GrammarMatchResult;
import net.pilgrim.vxml.grammar.VxmlGrammarMatcher;
import net.pilgrim.vxml.loader.DefaultVxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.DefaultSpeakerVerificationClient;
import net.pilgrim.vxml.speech.SpeakerVerificationClient;
import net.pilgrim.vxml.speech.ToneGenerator;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Array;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * State machine, Form Interpretation Algorithm (FIA), and VoiceXML 3.0 Data-Flow-Presentation (DFP)
 * execution engine for VoiceXML 2.0, 2.1, and 3.0 sessions bound to a SIP Call-ID.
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
    private final VxmlAudioLoader audioLoader;
    private final TtsClient ttsClient;
    private final AsrClient asrClient;
    private volatile VxmlTransferHandler transferHandler;
    private volatile SpeakerVerificationClient speakerVerificationClient;
    private final VxmlGrammarMatcher grammarMatcher;
    private volatile VxmlMedia media;
    private final Runnable onDialogComplete;

    private final Map<String, Object> sessionScope = new ConcurrentHashMap<>();
    private final Map<String, Object> documentScope = new ConcurrentHashMap<>();
    private final Map<String, Object> dialogScope = new ConcurrentHashMap<>();
    private final Map<String, String> documentProperties = new ConcurrentHashMap<>();
    private final Map<String, String> formProperties = new ConcurrentHashMap<>();
    private final Map<String, Object> exitVariables = new ConcurrentHashMap<>();
    private final Map<String, Integer> eventCounts = new ConcurrentHashMap<>();
    private final Set<String> executedBlocks = ConcurrentHashMap.newKeySet();

    private final LastResultMap lastResult = new LastResultMap();

    private VxmlDocument currentDoc;
    private String currentDocUri;
    private VxmlForm currentForm;
    private volatile VxmlState currentFlowState;
    private volatile StateMachineSession flowStateMachine;
    private VxmlField activeField;
    private VxmlRecord activeRecord;
    private VxmlTransfer activeTransfer;
    private VxmlSubdialog activeSubdialog;
    private VxmlSession activeSubdialogSession;
    private VxmlSpeaker activeSpeaker;
    private final StringBuilder dtmfBuffer = new StringBuilder();
    private final ByteArrayOutputStream utteranceRecordingBuffer = new ByteArrayOutputStream();
    private long utteranceRecordStartMs;
    private final ByteArrayOutputStream speakerAudioBuffer = new ByteArrayOutputStream();

    private List<PromptMark> activePromptMarks = List.of();
    private long activePromptStartMs;
    private String returnedEvent;
    private String returnedMessage;

    private volatile State state = State.READY;
    private final AtomicBoolean terminated = new AtomicBoolean(false);
    private ScheduledFuture<?> noInputTimer;
    private ScheduledFuture<?> recordingTimer;
    private ScheduledFuture<?> speakerTimer;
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
        this.transferHandler = VxmlTransferHandler.DEFAULT;
        this.speakerVerificationClient = new DefaultSpeakerVerificationClient();
        this.grammarMatcher = new VxmlGrammarMatcher(this.audioLoader);
        this.media = media != null ? media : VxmlMedia.noop();
        this.onDialogComplete = onDialogComplete;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.scheduler = scheduler != null ? scheduler : TIMER_SCHEDULER;
        this.traceListener = traceListener != null ? traceListener : VxmlTraceListener.NOOP;
        this.sessionScope.put("application.lastresult$", this.lastResult);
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

    public void setTransferHandler(VxmlTransferHandler transferHandler) {
        this.transferHandler = transferHandler != null ? transferHandler : VxmlTransferHandler.DEFAULT;
    }

    public void setSpeakerVerificationClient(SpeakerVerificationClient client) {
        this.speakerVerificationClient = client != null ? client : new DefaultSpeakerVerificationClient();
    }

    public Map<String, Object> getExitVariables() {
        return Collections.unmodifiableMap(exitVariables);
    }

    public String getReturnedEvent() {
        return returnedEvent;
    }

    public String getReturnedMessage() {
        return returnedMessage;
    }

    public VxmlState getCurrentFlowState() {
        return currentFlowState;
    }

    /**
     * Returns the underlying {@code :statemachine-core} {@link StateMachineSession} driving
     * VoiceXML 3.0 Data-Flow-Presentation (DFP) {@code <state>} flows, or {@code null} in pure FIA mode.
     */
    public StateMachineSession getFlowStateMachine() {
        return flowStateMachine;
    }

    public String getProperty(String name) {
        if (name == null) return null;
        String key = name.trim().toLowerCase();
        if (activeField != null) {
            for (VxmlProperty prop : activeField.getProperties()) {
                if (prop.getName().equalsIgnoreCase(key)) {
                    return prop.getValue();
                }
            }
        }
        if (formProperties.containsKey(key)) {
            return formProperties.get(key);
        }
        return documentProperties.get(key);
    }

    private boolean isRecordUtteranceEnabled() {
        return "true".equalsIgnoreCase(getProperty("recordutterance"));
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
        emit(VxmlTraceEvent.Type.SESSION_START, Map.of(
                "uri", currentDocUri != null ? currentDocUri : "",
                "version", currentDoc.getVersion(),
                "profile", currentDoc.getProfile().name()));
        setState(State.RUNNING);
        LOG.info("Starting VxmlSession (v{}, profile={}) for Call-ID: {}",
                currentDoc.getVersion(), currentDoc.getProfile(), callId);

        // 1. Initialize document scope (properties, vars, scripts, data)
        if (!initDocumentScope(currentDoc)) {
            return;
        }

        // 2. VoiceXML 3.0 DFP State Flow mode backed by :statemachine-core StateMachineSession
        if (!currentDoc.getStates().isEmpty()
                && (currentDoc.getForms().isEmpty() || currentDoc.getInitialState() != null)) {
            Optional<VxmlState> initialState = currentDoc.getFirstState();
            if (initialState.isPresent()) {
                startDfpStateMachine(initialState.get());
                return;
            }
        }

        // 3. Standard FIA mode: select initial form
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
        documentScope.clear();
        documentProperties.clear();

        for (VxmlProperty prop : doc.getProperties()) {
            documentProperties.put(prop.getName().toLowerCase(), prop.getValue());
        }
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
        for (VxmlScript script : doc.getScripts()) {
            if (!executeScriptElement(script, documentScope)) {
                return false;
            }
        }
        for (VxmlData data : doc.getDataElements()) {
            if (!executeDataElement(data, documentScope)) {
                return false;
            }
        }
        return state != State.TERMINATED;
    }

    private void transitionToForm(VxmlForm form) {
        this.currentForm = form;
        this.currentFlowState = null;
        this.dialogScope.clear();
        this.formProperties.clear();
        this.executedBlocks.clear();
        this.eventCounts.clear();
        this.activeField = null;
        this.activeRecord = null;
        this.activeTransfer = null;
        this.activeSubdialog = null;
        this.activeSpeaker = null;
        this.dtmfBuffer.setLength(0);

        for (VxmlProperty prop : form.getProperties()) {
            formProperties.put(prop.getName().toLowerCase(), prop.getValue());
        }

        LOG.debug("Transitioned to form '{}' for Call-ID: {}", form.getId(), callId);
        emit(VxmlTraceEvent.Type.FORM_ENTER, Map.of("formId", form.getId() != null ? form.getId() : ""));

        // Initialize form-level variables, scripts, and data
        for (VxmlFormItem item : form.getItems()) {
            if (item instanceof VxmlVar var) {
                if (!dialogScope.containsKey(var.getName()) && !sessionScope.containsKey(var.getName())) {
                    Object val = eval(var.getExpr());
                    if (val != null) {
                        dialogScope.put(var.getName(), val);
                    }
                } else if (sessionScope.containsKey(var.getName()) && !dialogScope.containsKey(var.getName())) {
                    dialogScope.put(var.getName(), sessionScope.get(var.getName()));
                }
            }
        }
    }

    // =========================================================================
    // VoiceXML 3.0 Data-Flow-Presentation (DFP) State Chart Flow Engine
    // Powered by :statemachine-core (StateMachineDefinition + StateMachineSession)
    // =========================================================================

    private void startDfpStateMachine(VxmlState initialState) {
        if (state == State.TERMINATED || initialState == null) {
            return;
        }
        Map<String, StateDefinition> smStates = new LinkedHashMap<>();
        List<Transition> smTransitions = new ArrayList<>();

        for (VxmlState vxmlState : currentDoc.getStates()) {
            List<Action> onEntryActions = vxmlState.getOnEntry().isEmpty()
                    ? List.of()
                    : List.of(wrapVxmlExecutables(vxmlState.getOnEntry(), true));
            List<Action> onExitActions = vxmlState.getOnExit().isEmpty()
                    ? List.of()
                    : List.of(wrapVxmlExecutables(vxmlState.getOnExit(), false));
            smStates.put(vxmlState.getId(), new StateDefinition(
                    vxmlState.getId(), vxmlState.isFinalState(), onEntryActions, onExitActions));

            for (VxmlTransition tr : vxmlState.getTransitions()) {
                List<Action> trActions = tr.getExecutables().isEmpty()
                        ? List.of()
                        : List.of(wrapVxmlExecutables(tr.getExecutables(), false));
                smTransitions.add(new Transition(
                        tr.getEvent(),
                        vxmlState.getId(),
                        tr.getTarget(),
                        tr.getCond(),
                        trActions
                ));
            }
        }

        StateMachineDefinition def = new StateMachineDefinition(
                callId,
                initialState.getId(),
                "current_state",
                List.of(),
                List.of(),
                smTransitions,
                smStates
        );

        StateMachineSession sm = new StateMachineSession(callId, def, false);
        syncScopesToStateMachine(sm);

        sm.addListener(new StateMachineListener() {
            @Override
            public void onStateEntered(String stateId, boolean finalState) {
                currentFlowState = currentDoc.findState(stateId).orElse(null);
                emit(VxmlTraceEvent.Type.STATE_ENTER, Map.of("stateId", stateId, "final", finalState));
            }

            @Override
            public void onStateExited(String stateId) {
                emit(VxmlTraceEvent.Type.STATE_EXIT, Map.of("stateId", stateId));
            }

            @Override
            public void onStateChanged(String fromState, String toState, Event triggerEvent) {
                emit(VxmlTraceEvent.Type.STATE_TRANSITION, Map.of(
                        "from", fromState != null ? fromState : "",
                        "to", toState != null ? toState : "",
                        "event", triggerEvent != null && triggerEvent.getName() != null ? triggerEvent.getName() : ""));
                if (currentDoc.findState(toState).isEmpty()) {
                    Optional<VxmlForm> nextForm = currentDoc.findForm(toState);
                    if (nextForm.isPresent()) {
                        flowStateMachine = null;
                        currentFlowState = null;
                        transitionToForm(nextForm.get());
                        runFia();
                    } else {
                        LOG.warn("VoiceXML 3.0 transition target '{}' not found for Call-ID: {}", toState, callId);
                        terminate();
                    }
                }
            }

            @Override
            public void onTerminated() {
                terminate();
            }
        });

        this.flowStateMachine = sm;
        setState(State.RUNNING);
        sm.start();

        if (!sm.isTerminated() && state != State.TERMINATED && state != State.PLAYING_PROMPT && flowStateMachine == sm) {
            setState(State.WAITING_FOR_EVENT);
        }
    }

    private Action wrapVxmlExecutables(List<VxmlExecutable> executables, boolean emitPromptDoneOnAsyncFinish) {
        return (smSession, ev) -> {
            if (state == State.TERMINATED) {
                return;
            }
            if (ev != null) {
                dialogScope.put("_event", ev.getName());
                Object data = ev.getProperty("data");
                if (data != null) {
                    dialogScope.put("_eventData", data);
                }
            }
            AtomicBoolean completedSync = new AtomicBoolean(false);
            executeExecutablesAsync(executables, 0, control -> {
                syncScopesToStateMachine(smSession);
                if (control.isExit() || control.isReturn()) {
                    smSession.terminate();
                } else if (control.isGoto()) {
                    handleGoto(control.getGotoTarget());
                } else if (!completedSync.get() && emitPromptDoneOnAsyncFinish && !smSession.isTerminated() && state != State.TERMINATED) {
                    setState(State.WAITING_FOR_EVENT);
                    smSession.processEvent(new Event("prompt.done", callId, Map.of()));
                }
            });
            completedSync.set(true);
            syncScopesToStateMachine(smSession);
        };
    }

    private void syncScopesToStateMachine(StateMachineSession sm) {
        if (sm == null) return;
        Map<String, Object> target = sm.getVariables();
        target.putAll(sessionScope);
        target.putAll(documentScope);
        target.putAll(dialogScope);
    }

    /**
     * Dispatches an event to the active VoiceXML 3.0 DFP {@code <state>} flow machine
     * backed by {@link StateMachineSession} (e.g. {@code dtmf.1}, {@code speech.match}, or custom events).
     */
    public boolean sendEvent(String eventName, Object eventData) {
        StateMachineSession sm = this.flowStateMachine;
        if (state == State.TERMINATED || sm == null || sm.isTerminated() || eventName == null) {
            return false;
        }
        dialogScope.put("_event", eventName);
        if (eventData != null) {
            dialogScope.put("_eventData", eventData);
        } else {
            dialogScope.remove("_eventData");
        }
        syncScopesToStateMachine(sm);

        Event.Builder evBuilder = Event.builder(eventName).source(callId);
        if (eventData != null) {
            evBuilder.param("data", eventData);
        }
        boolean matched = sm.processEvent(evBuilder.build());
        if (!sm.isTerminated() && state != State.TERMINATED && state != State.PLAYING_PROMPT && flowStateMachine == sm) {
            setState(State.WAITING_FOR_EVENT);
        }
        return matched;
    }

    // =========================================================================
    // Form Interpretation Algorithm (FIA)
    // =========================================================================

    /**
     * Executes the Form Interpretation Algorithm (FIA) main loop.
     */
    public synchronized void runFia() {
        if (state == State.TERMINATED) {
            return;
        }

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
                    String blockKey = getItemKey(block);
                    executedBlocks.add(blockKey);

                    executeExecutablesAsync(block.getExecutables(), 0, control -> {
                        if (control.isExit() || control.isReturn()) {
                            terminate();
                        } else if (control.isGoto()) {
                            handleGoto(control.getGotoTarget());
                        } else if (!control.isEventHandled()) {
                            runFia();
                        }
                    });
                    return;
                }
                case VxmlData data -> {
                    executedBlocks.add(getItemKey(data));
                    if (!executeDataElement(data, dialogScope)) {
                        return;
                    }
                }
                case VxmlScript script -> {
                    executedBlocks.add(getItemKey(script));
                    if (!executeScriptElement(script, dialogScope)) {
                        return;
                    }
                }
                case VxmlField field -> {
                    enterField(field);
                    return;
                }
                case VxmlRecord record -> {
                    enterRecord(record);
                    return;
                }
                case VxmlSubdialog subdialog -> {
                    enterSubdialog(subdialog);
                    return;
                }
                case VxmlTransfer transfer -> {
                    enterTransfer(transfer);
                    return;
                }
                case VxmlSpeaker speaker -> {
                    enterSpeaker(speaker);
                    return;
                }
                case VxmlVar _ -> {
                    // handled during form initialization
                }
            }
        }
    }

    private void enterField(VxmlField field) {
        activeField = field;
        activeRecord = null;
        activeTransfer = null;
        activeSpeaker = null;
        dtmfBuffer.setLength(0);
        utteranceRecordingBuffer.reset();
        utteranceRecordStartMs = clock.millis();

        RenderedPrompt rendered = renderPromptsDetailed(field.getPrompts());
        byte[] promptAudio = rendered.audio();
        boolean bargeIn = isBargeInAllowed(field.getPrompts());
        long timeoutMs = getPromptTimeout(field.getPrompts());

        emit(VxmlTraceEvent.Type.FIELD_ENTER, Map.of(
                "field", field.getName() != null ? field.getName() : "",
                "timeoutMs", timeoutMs,
                "bargeIn", bargeIn));
        setState(State.WAITING_FOR_INPUT);
        startNoInputTimer(timeoutMs);

        if (promptAudio.length > 0 && media != null) {
            playPromptWithMarks(rendered, bargeIn, () -> {});
        } else if (!rendered.marks().isEmpty()) {
            recordReachedMark(rendered.marks().get(rendered.marks().size() - 1));
        }
    }

    private void enterRecord(VxmlRecord record) {
        activeRecord = record;
        activeField = null;
        activeTransfer = null;
        activeSpeaker = null;

        RenderedPrompt rendered = renderPromptsDetailed(record.getPrompts());
        byte[] promptAudio = rendered.audio();
        boolean bargeIn = isBargeInAllowed(record.getPrompts());

        if (promptAudio.length > 0 && media != null) {
            setState(State.RUNNING);
            playPromptWithMarks(rendered, bargeIn, () -> startRecordPhase(record));
        } else {
            startRecordPhase(record);
        }
    }

    private void enterSubdialog(VxmlSubdialog subdialog) {
        activeSubdialog = subdialog;
        activeField = null;

        String rawSrc = resolveSrcOrExpr(subdialog.getSrc(), subdialog.getSrcExpr());
        if (rawSrc == null || rawSrc.isBlank()) {
            throwEvent("error.semantic", "Subdialog missing src/srcexpr");
            return;
        }

        emit(VxmlTraceEvent.Type.SUBDIALOG_START, Map.of(
                "name", subdialog.getName(),
                "src", rawSrc));

        try {
            VxmlDocument subDoc;
            String subUri;
            if (rawSrc.startsWith("#")) {
                Optional<VxmlForm> targetForm = currentDoc.findForm(rawSrc);
                if (targetForm.isEmpty()) {
                    throwEvent("error.badfetch", "Subdialog fragment not found: " + rawSrc);
                    return;
                }
                subDoc = new VxmlDocument(currentDoc.getVersion(), currentDoc.getXmlns(), currentDoc.getProfile(),
                        currentDoc.getVars(), List.of(targetForm.get()),
                        currentDoc.getProperties(), List.of(), List.of(), currentDoc.getCatches(), List.of(), null);
                subUri = currentDocUri;
            } else {
                subUri = documentLoader.resolveUri(currentDocUri, rawSrc);
                subDoc = documentLoader.loadDocument(subUri);
            }

            // Use a non-stealing media wrapper so parent listeners remain intact on return
            VxmlSession child = new VxmlSession(
                    callId + ":sub:" + subdialog.getName(),
                    subDoc,
                    subUri,
                    documentLoader,
                    audioLoader,
                    ttsClient,
                    asrClient,
                    media,
                    () -> onSubdialogComplete(subdialog),
                    clock,
                    scheduler,
                    traceListener
            );
            child.setTransferHandler(transferHandler);
            child.setSpeakerVerificationClient(speakerVerificationClient);

            // Restore parent media listeners because child constructor attached itself
            this.media.setDtmfListener(this::onDtmf);
            this.media.setAudioInputListener(this::onAudioInput);

            for (VxmlParam param : subdialog.getParams()) {
                Object val = param.getExpr() != null ? eval(param.getExpr()) : param.getValue();
                child.setSessionVariable(param.getName(), val);
            }
            for (String varName : subdialog.getNamelist()) {
                Object val = lookupVariable(varName);
                if (val != null) {
                    child.setSessionVariable(varName, val);
                }
            }

            this.activeSubdialogSession = child;
            child.start();
        } catch (Exception e) {
            LOG.warn("Failed loading subdialog '{}' from '{}': {}", subdialog.getName(), rawSrc, e.getMessage());
            activeSubdialog = null;
            activeSubdialogSession = null;
            throwEvent("error.badfetch", e.getMessage());
        }
    }

    private synchronized void onSubdialogComplete(VxmlSubdialog subdialog) {
        VxmlSession child = this.activeSubdialogSession;
        this.activeSubdialogSession = null;
        this.activeSubdialog = null;
        if (state == State.TERMINATED || child == null) {
            return;
        }

        // Re-attach parent media listeners
        if (media != null) {
            media.setDtmfListener(this::onDtmf);
            media.setAudioInputListener(this::onAudioInput);
        }

        emit(VxmlTraceEvent.Type.SUBDIALOG_END, Map.of("name", subdialog.getName()));

        if (child.getReturnedEvent() != null && !child.getReturnedEvent().isBlank()) {
            throwEvent(child.getReturnedEvent(), child.getReturnedMessage());
            return;
        }

        Map<String, Object> returnedValues = new LinkedHashMap<>(child.getExitVariables());
        dialogScope.put(subdialog.getName(), returnedValues);

        if (subdialog.getFilled() != null) {
            executeExecutablesAsync(subdialog.getFilled().getExecutables(), 0, control -> {
                if (control.isExit() || control.isReturn()) {
                    terminate();
                } else if (control.isGoto()) {
                    handleGoto(control.getGotoTarget());
                } else if (!control.isEventHandled()) {
                    runFia();
                }
            });
            return;
        }

        runFia();
    }

    private void enterTransfer(VxmlTransfer transfer) {
        activeTransfer = transfer;
        activeField = null;

        String dest = resolveSrcOrExpr(transfer.getDest(), transfer.getDestExpr());
        String aai = resolveSrcOrExpr(transfer.getAai(), transfer.getAaiExpr());

        Runnable invokeTransfer = () -> {
            if (state == State.TERMINATED) {
                return;
            }
            if (dest == null || dest.isBlank()) {
                activeTransfer = null;
                throwEvent("error.connection.baddestination", "Transfer destination is blank");
                return;
            }

            VxmlTransferHandler.TransferRequest req = new VxmlTransferHandler.TransferRequest(
                    callId, dest, transfer.getType(), transfer.getConnectTimeoutMs(), transfer.getMaxTimeMs(), aai
            );
            VxmlTransferHandler.TransferResult result = transferHandler.execute(req);
            if (result == null) {
                result = VxmlTransferHandler.TransferResult.completed("unknown", 0L);
            }

            emit(VxmlTraceEvent.Type.TRANSFER, Map.of(
                    "name", transfer.getName(),
                    "dest", dest,
                    "type", transfer.getType().name(),
                    "outcome", result.outcome() != null ? result.outcome() : ""));

            if (result.isError()) {
                String errEvent = result.errorEvent();
                throwEvent(errEvent, "Transfer failed: " + errEvent);
                activeTransfer = null;
                return;
            }

            if (transfer.getType() == VxmlTransfer.Type.BLIND) {
                dialogScope.put(transfer.getName(), result.outcome());
                dialogScope.put(transfer.getName() + "$.duration", result.durationMs());
                activeTransfer = null;
                if (!throwEvent("connection.disconnect.transfer", "Blind transfer completed")) {
                    terminate();
                }
                return;
            }

            dialogScope.put(transfer.getName(), result.outcome());
            dialogScope.put(transfer.getName() + "$.duration", result.durationMs());
            if (result.utterance() != null) {
                dialogScope.put(transfer.getName() + "$.utterance", result.utterance());
            }
            if (result.inputMode() != null) {
                dialogScope.put(transfer.getName() + "$.inputmode", result.inputMode());
            }
            activeTransfer = null;

            if (transfer.getFilled() != null) {
                executeExecutablesAsync(transfer.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit() || control.isReturn()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else if (!control.isEventHandled()) {
                        runFia();
                    }
                });
                return;
            }
            runFia();
        };

        RenderedPrompt rendered = renderPromptsDetailed(transfer.getPrompts());
        if (rendered.audio().length > 0 && media != null) {
            setState(State.PLAYING_PROMPT);
            playPromptWithMarks(rendered, isBargeInAllowed(transfer.getPrompts()), invokeTransfer);
        } else {
            invokeTransfer.run();
        }
    }

    private void enterSpeaker(VxmlSpeaker speaker) {
        activeSpeaker = speaker;
        activeField = null;
        speakerAudioBuffer.reset();

        RenderedPrompt rendered = renderPromptsDetailed(speaker.getPrompts());
        Runnable beginVerificationCapture = () -> {
            if (state == State.TERMINATED) return;
            if (speaker.isBeep() && media != null) {
                byte[] beep = ToneGenerator.generateTone(1000, 300);
                media.playAudio(beep, false, () -> startSpeakerCapture(speaker));
            } else {
                startSpeakerCapture(speaker);
            }
        };

        if (rendered.audio().length > 0 && media != null) {
            setState(State.PLAYING_PROMPT);
            playPromptWithMarks(rendered, isBargeInAllowed(speaker.getPrompts()), beginVerificationCapture);
        } else {
            beginVerificationCapture.run();
        }
    }

    private synchronized void startSpeakerCapture(VxmlSpeaker speaker) {
        if (state == State.TERMINATED) return;
        setState(State.VERIFYING_SPEAKER);
        if (media != null) {
            media.startRecording();
        }
        cancelSpeakerTimer();
        speakerTimer = scheduler.schedule(this::onSpeakerCaptureComplete, speaker.getMaxtimeMs(), TimeUnit.MILLISECONDS);
    }

    private void cancelSpeakerTimer() {
        if (speakerTimer != null) {
            speakerTimer.cancel(false);
            speakerTimer = null;
        }
    }

    /**
     * Completes VoiceXML 3.0 {@code <speaker>} biometric audio capture and invokes {@link SpeakerVerificationClient}.
     */
    public synchronized void onSpeakerCaptureComplete() {
        if (activeSpeaker == null || state != State.VERIFYING_SPEAKER) {
            return;
        }
        cancelSpeakerTimer();
        VxmlSpeaker speaker = activeSpeaker;
        activeSpeaker = null;

        byte[] recorded = (media != null && media.isRecording()) ? media.stopRecording() : new byte[0];
        byte[] captured = recorded.length > 0 ? recorded : speakerAudioBuffer.toByteArray();
        speakerAudioBuffer.reset();

        String claimant = resolveSrcOrExpr(speaker.getClaimant(), speaker.getClaimantExpr());
        try {
            SpeakerVerificationClient.SpeakerVerificationResult res =
                    speakerVerificationClient.process(captured, speaker.getMode(), claimant, speaker.getThreshold())
                            .block(Duration.ofSeconds(10));
            if (res == null) {
                res = SpeakerVerificationClient.SpeakerVerificationResult.rejected(claimant, 0.0);
            }

            dialogScope.put(speaker.getName(), res.decision());
            dialogScope.put(speaker.getName() + "$.decision", res.decision());
            dialogScope.put(speaker.getName() + "$.score", res.score());
            dialogScope.put(speaker.getName() + "$.claimant", res.claimant() != null ? res.claimant() : "");

            emit(VxmlTraceEvent.Type.SPEAKER_VERIFICATION, Map.of(
                    "name", speaker.getName(),
                    "mode", speaker.getMode().name(),
                    "decision", res.decision(),
                    "score", res.score(),
                    "claimant", res.claimant() != null ? res.claimant() : ""));

            if (speaker.getFilled() != null) {
                executeExecutablesAsync(speaker.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit() || control.isReturn()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else if (!control.isEventHandled()) {
                        setState(State.RUNNING);
                        runFia();
                    }
                });
                return;
            }
            setState(State.RUNNING);
            runFia();
        } catch (Exception e) {
            LOG.warn("Speaker verification failed for Call-ID {}: {}", callId, e.getMessage());
            throwEvent("error.speaker", e.getMessage());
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
                if (fc.isExit() || fc.isReturn()) {
                    terminate();
                } else if (fc.isGoto()) {
                    handleGoto(fc.getGotoTarget());
                } else if (!fc.isEventHandled()) {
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

        for (VxmlFormItem item : currentForm.getItems()) {
            switch (item) {
                case VxmlVar _ -> {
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
                case VxmlData data -> {
                    String key = getItemKey(data);
                    if (!executedBlocks.contains(key)) {
                        if (VxmlExpressionEvaluator.evaluateCondition(data.getCond(), dialogScope, documentScope, sessionScope)) {
                            return data;
                        }
                    }
                }
                case VxmlScript script -> {
                    String key = getItemKey(script);
                    if (!executedBlocks.contains(key)) {
                        return script;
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
                case VxmlSubdialog subdialog -> {
                    if (!dialogScope.containsKey(subdialog.getName())) {
                        if (VxmlExpressionEvaluator.evaluateCondition(subdialog.getCond(), dialogScope, documentScope, sessionScope)) {
                            return subdialog;
                        }
                    }
                }
                case VxmlTransfer transfer -> {
                    if (!dialogScope.containsKey(transfer.getName())) {
                        if (VxmlExpressionEvaluator.evaluateCondition(transfer.getCond(), dialogScope, documentScope, sessionScope)) {
                            return transfer;
                        }
                    }
                }
                case VxmlSpeaker speaker -> {
                    if (!dialogScope.containsKey(speaker.getName())) {
                        if (VxmlExpressionEvaluator.evaluateCondition(speaker.getCond(), dialogScope, documentScope, sessionScope)) {
                            return speaker;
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
        if (activeSubdialogSession != null) {
            activeSubdialogSession.onDtmf(digit);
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
                captureMarkOnBargeIn();
                media.stopAudio();
                if (activeRecord != null && state != State.RECORDING) {
                    beginRecording(activeRecord);
                }
            } else {
                return; // Barge-in not permitted, ignore
            }
        }

        // VoiceXML 3.0 DFP State Flow dispatch
        if (currentFlowState != null && state == State.WAITING_FOR_EVENT) {
            if (sendEvent("dtmf." + digit, String.valueOf(digit))) {
                return;
            }
            sendEvent("dtmf", String.valueOf(digit));
            return;
        }

        cancelNoInputTimer();

        if (state == State.VERIFYING_SPEAKER && activeSpeaker != null) {
            onSpeakerCaptureComplete();
            return;
        }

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

        GrammarMatchResult result = grammarMatcher.match(activeField, dtmfBuffer.toString(), this::resolveGrammarSrc);

        if (result.isMatch()) {
            String value = result.getValue();
            String rawInput = dtmfBuffer.toString();
            emit(VxmlTraceEvent.Type.GRAMMAR_MATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "value", value != null ? value : "",
                    "mode", "dtmf"));
            dialogScope.put(activeField.getName(), value);
            dialogScope.put(activeField.getName() + "$.utterance", rawInput);
            dialogScope.put(activeField.getName() + "$.confidence", 1.0);
            dialogScope.put(activeField.getName() + "$.inputmode", "dtmf");
            updateLastResult(rawInput, value, 1.0, "dtmf");
            dtmfBuffer.setLength(0);

            if (result.getNextTarget() != null) {
                handleGoto(result.getNextTarget());
                return;
            }

            if (activeField.getFilled() != null) {
                executeExecutablesAsync(activeField.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit() || control.isReturn()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else if (!control.isEventHandled()) {
                        activeField = null;
                        runFia();
                    }
                });
                return;
            }

            activeField = null;
            runFia();
        } else if (result.isIncomplete()) {
            startNoInputTimer(5000L);
        } else if (result.isNoMatch()) {
            String rawInput = dtmfBuffer.toString();
            emit(VxmlTraceEvent.Type.GRAMMAR_NOMATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "input", rawInput,
                    "mode", "dtmf"));
            updateLastResult(rawInput, null, 0.0, "dtmf");
            dtmfBuffer.setLength(0);
            handleNoMatch();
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
        if (activeSubdialogSession != null) {
            activeSubdialogSession.onSpeech(utterance);
            return;
        }

        LOG.info("Received speech utterance '{}' for Call-ID: {} (activeField: {}, state: {})",
                utterance, callId, activeField != null ? activeField.getName() : "none", state);

        // Barge-in check: stop audio if currently playing and barge-in allowed
        if (media != null && media.isAudioPlaying()) {
            if (media.isBargeInAllowed()) {
                captureMarkOnBargeIn();
                media.stopAudio();
            } else {
                return;
            }
        }

        if (currentFlowState != null && state == State.WAITING_FOR_EVENT) {
            if (sendEvent("speech.match", utterance)) {
                return;
            }
            sendEvent("speech", utterance);
            return;
        }

        cancelNoInputTimer();

        if (activeField == null) {
            return;
        }

        emit(VxmlTraceEvent.Type.SPEECH_RECEIVED, Map.of("utterance", utterance));
        GrammarMatchResult result = grammarMatcher.matchVoice(activeField, utterance, this::resolveGrammarSrc);

        if (result.isMatch()) {
            String value = result.getValue();
            emit(VxmlTraceEvent.Type.GRAMMAR_MATCH, Map.of(
                    "field", activeField.getName() != null ? activeField.getName() : "",
                    "value", value != null ? value : "",
                    "mode", "voice"));
            dialogScope.put(activeField.getName(), value);
            dialogScope.put(activeField.getName() + "$.utterance", utterance);
            dialogScope.put(activeField.getName() + "$.confidence", 1.0);
            dialogScope.put(activeField.getName() + "$.inputmode", "voice");
            updateLastResult(utterance, value, 1.0, "voice");

            if (result.getNextTarget() != null) {
                handleGoto(result.getNextTarget());
                return;
            }

            if (activeField.getFilled() != null) {
                executeExecutablesAsync(activeField.getFilled().getExecutables(), 0, control -> {
                    if (control.isExit() || control.isReturn()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else if (!control.isEventHandled()) {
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
            updateLastResult(utterance, null, 0.0, "voice");
            LOG.info("Utterance '{}' did not match active field '{}'", utterance, activeField.getName());
            handleNoMatch();
        }
    }

    /**
     * Feeds incoming PCM-16LE audio bytes into the ASR recognizer, utterance recorder, or SIV capture.
     */
    @Override
    public void onAudioInput(byte[] pcmAudio) {
        if (state == State.TERMINATED || pcmAudio == null || pcmAudio.length == 0) {
            return;
        }
        if (activeSubdialogSession != null) {
            activeSubdialogSession.onAudioInput(pcmAudio);
            return;
        }

        if (state == State.VERIFYING_SPEAKER && activeSpeaker != null) {
            synchronized (this) {
                speakerAudioBuffer.writeBytes(pcmAudio);
            }
            return;
        }

        if (activeField == null) {
            return;
        }

        // VoiceXML 2.1 (§10) recordutterance property support
        if (isRecordUtteranceEnabled()) {
            synchronized (this) {
                if (utteranceRecordingBuffer.size() == 0) {
                    utteranceRecordStartMs = clock.millis();
                }
                utteranceRecordingBuffer.writeBytes(pcmAudio);
            }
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

    private void updateLastResult(String utterance, String interpretation, double confidence, String inputMode) {
        lastResult.put("utterance", utterance != null ? utterance : "");
        lastResult.put("interpretation", interpretation != null ? interpretation : "");
        lastResult.put("confidence", confidence);
        lastResult.put("inputmode", inputMode != null ? inputMode : "");

        if (isRecordUtteranceEnabled()) {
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
            Object val = eval(grammar.getSrcExpr());
            if (val != null && !val.toString().isBlank()) {
                return documentLoader.resolveUri(currentDocUri, val.toString());
            }
        }
        if (grammar.getSrc() != null && !grammar.getSrc().isBlank()) {
            return documentLoader.resolveUri(currentDocUri, grammar.getSrc());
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
        if (field.getType() != null && !field.getType().isBlank()) {
            return field.getType();
        }
        return null;
    }

    private void handleNoMatch() {
        if (throwEvent("nomatch", "No grammar matched input")) {
            return;
        }
        if (activeField != null && activeField.getNoMatch() != null) {
            executeExecutablesAsync(activeField.getNoMatch().getExecutables(), 0, control -> {
                if (control.isExit() || control.isReturn()) {
                    terminate();
                } else if (control.isGoto()) {
                    handleGoto(control.getGotoTarget());
                } else if (!control.isEventHandled()) {
                    runFia();
                }
            });
            return;
        }
        runFia();
    }

    private void onNoInput() {
        synchronized (this) {
            if (state == State.TERMINATED || activeField == null) {
                return;
            }
            LOG.info("No-input timeout reached for field '{}' (Call-ID: {})", activeField.getName(), callId);
            emit(VxmlTraceEvent.Type.NO_INPUT, Map.of("field", activeField.getName() != null ? activeField.getName() : ""));
            if (throwEvent("noinput", "No input timeout")) {
                return;
            }
            if (activeField.getNoInput() != null) {
                executeExecutablesAsync(activeField.getNoInput().getExecutables(), 0, control -> {
                    if (control.isExit() || control.isReturn()) {
                        terminate();
                    } else if (control.isGoto()) {
                        handleGoto(control.getGotoTarget());
                    } else if (!control.isEventHandled()) {
                        runFia();
                    }
                });
                return;
            }
            runFia();
        }
    }

    // =========================================================================
    // W3C Hierarchical Event Dispatch (<throw> / <catch>)
    // =========================================================================

    /**
     * Throws a VoiceXML event and dispatches it to the closest matching {@code <catch>} handler
     * (item scope -> form scope -> document scope) or active VoiceXML 3.0 {@code <state>} transition.
     *
     * @return {@code true} if a catch handler or state transition handled the event
     */
    public synchronized boolean throwEvent(String eventName, String message) {
        if (state == State.TERMINATED || eventName == null || eventName.isBlank()) {
            return false;
        }
        String cleanEvent = eventName.trim();
        int count = eventCounts.merge(cleanEvent, 1, Integer::sum);
        dialogScope.put("_event", cleanEvent);
        dialogScope.put("_message", message != null ? message : "");

        emit(VxmlTraceEvent.Type.EVENT_THROWN, Map.of(
                "event", cleanEvent,
                "message", message != null ? message : "",
                "count", count));

        // VoiceXML 3.0 DFP State Flow transition check
        if (currentFlowState != null) {
            if (sendEvent(cleanEvent, message)) {
                return true;
            }
        }

        VxmlCatch matched = findBestCatch(cleanEvent, count);
        if (matched == null) {
            return false;
        }

        emit(VxmlTraceEvent.Type.EVENT_CAUGHT, Map.of("event", cleanEvent, "count", count));
        executeExecutablesAsync(matched.getExecutables(), 0, control -> {
            if (control.isExit() || control.isReturn()) {
                terminate();
            } else if (control.isGoto()) {
                handleGoto(control.getGotoTarget());
            } else if (!control.isEventHandled() && state != State.TERMINATED) {
                if (currentFlowState != null) {
                    setState(State.WAITING_FOR_EVENT);
                } else {
                    runFia();
                }
            }
        });
        return true;
    }

    private VxmlCatch findBestCatch(String eventName, int actualCount) {
        List<List<VxmlCatch>> scopes = new ArrayList<>();
        if (activeField != null && !activeField.getCatches().isEmpty()) {
            scopes.add(activeField.getCatches());
        } else if (activeRecord != null && !activeRecord.getCatches().isEmpty()) {
            scopes.add(activeRecord.getCatches());
        } else if (activeTransfer != null && !activeTransfer.getCatches().isEmpty()) {
            scopes.add(activeTransfer.getCatches());
        } else if (activeSubdialog != null && !activeSubdialog.getCatches().isEmpty()) {
            scopes.add(activeSubdialog.getCatches());
        } else if (activeSpeaker != null && !activeSpeaker.getCatches().isEmpty()) {
            scopes.add(activeSpeaker.getCatches());
        }
        if (currentForm != null && !currentForm.getCatches().isEmpty()) {
            scopes.add(currentForm.getCatches());
        }
        if (currentDoc != null && !currentDoc.getCatches().isEmpty()) {
            scopes.add(currentDoc.getCatches());
        }

        for (List<VxmlCatch> scopeCatches : scopes) {
            VxmlCatch best = selectBestCatchInScope(scopeCatches, eventName, actualCount);
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private VxmlCatch selectBestCatchInScope(List<VxmlCatch> catches, String eventName, int actualCount) {
        VxmlCatch best = null;
        int bestSpecificity = -1;
        int bestCount = -1;

        for (VxmlCatch c : catches) {
            if (!c.matchesEvent(eventName)) continue;
            if (c.getCount() > actualCount) continue;
            if (!VxmlExpressionEvaluator.evaluateCondition(c.getCond(), dialogScope, documentScope, sessionScope)) {
                continue;
            }
            int specificity = computeEventSpecificity(c, eventName);
            if (specificity > bestSpecificity || (specificity == bestSpecificity && c.getCount() > bestCount)) {
                best = c;
                bestSpecificity = specificity;
                bestCount = c.getCount();
            }
        }
        return best;
    }

    private int computeEventSpecificity(VxmlCatch catchHandler, String eventName) {
        if (catchHandler.getEvents().isEmpty()) {
            return 0;
        }
        int maxSpec = 0;
        for (String pattern : catchHandler.getEvents()) {
            if (pattern.equals(eventName)) {
                return 1000 + pattern.length();
            }
            if (".".equals(pattern) || "*".equals(pattern)) {
                maxSpec = Math.max(maxSpec, 1);
            } else if (eventName.startsWith(pattern + ".")) {
                maxSpec = Math.max(maxSpec, 10 + pattern.length());
            }
        }
        return maxSpec;
    }

    // =========================================================================
    // <data> and <script> Execution (VoiceXML 2.1 §2, §4)
    // =========================================================================

    private boolean executeDataElement(VxmlData data, Map<String, Object> targetScope) {
        String resolvedSrc = resolveSrcOrExpr(data.getSrc(), data.getSrcExpr());
        if (resolvedSrc == null || resolvedSrc.isBlank()) {
            throwEvent("error.badfetch", "Missing src/srcexpr in <data>");
            return false;
        }
        String finalUri = documentLoader.resolveUri(currentDocUri, resolvedSrc);
        if (!data.getNamelist().isEmpty() && (finalUri.startsWith("http://") || finalUri.startsWith("https://"))) {
            StringBuilder query = new StringBuilder(finalUri.contains("?") ? "&" : "?");
            boolean first = true;
            for (String paramName : data.getNamelist()) {
                Object val = lookupVariable(paramName);
                if (!first) query.append('&');
                first = false;
                query.append(URLEncoder.encode(paramName, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(val != null ? val.toString() : "", StandardCharsets.UTF_8));
            }
            finalUri = finalUri + query;
        }

        try {
            Document dom = documentLoader.loadXmlDom(finalUri);
            if (data.getName() != null && !data.getName().isBlank()) {
                targetScope.put(data.getName(), dom);
            }
            emit(VxmlTraceEvent.Type.DATA_FETCH, Map.of(
                    "name", data.getName() != null ? data.getName() : "",
                    "uri", finalUri));
            return true;
        } catch (Exception e) {
            LOG.warn("Failed fetching <data name='{}'> from '{}': {}", data.getName(), finalUri, e.getMessage());
            if (!throwEvent("error.badfetch", e.getMessage())) {
                terminate();
            }
            return false;
        }
    }

    private boolean executeScriptElement(VxmlScript script, Map<String, Object> targetScope) {
        try {
            String code = script.getInlineContent();
            String resolvedSrc = resolveSrcOrExpr(script.getSrc(), script.getSrcExpr());
            if (resolvedSrc != null && !resolvedSrc.isBlank()) {
                String finalUri = documentLoader.resolveUri(currentDocUri, resolvedSrc);
                code = documentLoader.loadRawContent(finalUri);
                emit(VxmlTraceEvent.Type.SCRIPT_EXEC, Map.of("uri", finalUri));
            } else {
                emit(VxmlTraceEvent.Type.SCRIPT_EXEC, Map.of("inline", true));
            }
            VxmlScriptExecutor.execute(code, targetScope, dialogScope, documentScope, sessionScope);
            return true;
        } catch (Exception e) {
            LOG.warn("Failed executing <script>: {}", e.getMessage());
            if (!throwEvent("error.badfetch", e.getMessage())) {
                terminate();
            }
            return false;
        }
    }

    // =========================================================================
    // Transitions (<goto>)
    // =========================================================================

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
                        switch (item) {
                            case VxmlBlock block -> {
                                String blockKey = getItemKey(block);
                                executedBlocks.add(blockKey);
                                executeExecutablesAsync(block.getExecutables(), 0, control -> {
                                    if (control.isExit() || control.isReturn()) {
                                        terminate();
                                    } else if (control.isGoto()) {
                                        handleGoto(control.getGotoTarget());
                                    } else if (!control.isEventHandled()) {
                                        runFia();
                                    }
                                });
                                return;
                            }
                            case VxmlField field -> {
                                enterField(field);
                                return;
                            }
                            case VxmlRecord record -> {
                                enterRecord(record);
                                return;
                            }
                            case VxmlSubdialog subdialog -> {
                                enterSubdialog(subdialog);
                                return;
                            }
                            case VxmlTransfer transfer -> {
                                enterTransfer(transfer);
                                return;
                            }
                            case VxmlSpeaker speaker -> {
                                enterSpeaker(speaker);
                                return;
                            }
                            default -> {}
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
                Optional<VxmlState> nextState = currentDoc.findState(target);
                if (nextState.isPresent()) {
                    startDfpStateMachine(nextState.get());
                } else {
                    LOG.warn("Target form/state '{}' not found in current document for Call-ID: {}", target, callId);
                    terminate();
                }
            }
            return;
        }

        // External document reference
        String[] parts = target.split("#", 2);
        String docUri = parts[0];
        String formId = parts.length > 1 ? "#" + parts[1] : null;

        String resolvedUri = documentLoader.resolveUri(currentDocUri, docUri);
        try {
            VxmlDocument newDoc = documentLoader.loadDocument(resolvedUri);
            this.currentDoc = newDoc;
            this.currentDocUri = resolvedUri;
            if (!initDocumentScope(newDoc)) {
                return;
            }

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
            if (!throwEvent("error.badfetch", e.getMessage())) {
                terminate();
            }
        }
    }

    // =========================================================================
    // Executable Content Engine
    // =========================================================================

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
                case VxmlData data -> {
                    if (!executeDataElement(data, dialogScope)) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                }
                case VxmlScript script -> {
                    if (!executeScriptElement(script, dialogScope)) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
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
                        String target = resolveGotoTarget(gotoNode);
                        onComplete.accept(FlowControl.gotoTarget(target));
                    }
                    return;
                }
                case VxmlExit exitNode -> {
                    if (exitNode.getNamelist() != null && !exitNode.getNamelist().isBlank()) {
                        captureNamelistVariables(Arrays.asList(exitNode.getNamelist().trim().split("\\s+")));
                    }
                    if (exitNode.getExpr() != null && !exitNode.getExpr().isBlank()) {
                        Object val = eval(exitNode.getExpr());
                        if (val != null) {
                            exitVariables.put("_expr", val);
                        }
                    }
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.exit());
                    }
                    return;
                }
                case VxmlDisconnect discNode -> {
                    captureNamelistVariables(discNode.getNamelist());
                    emit(VxmlTraceEvent.Type.DISCONNECT, Map.of("namelist", discNode.getNamelist()));
                    if (throwEvent("connection.disconnect.hangup", "Disconnect executed")) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.exit());
                    }
                    return;
                }
                case VxmlReturn returnNode -> {
                    captureNamelistVariables(returnNode.getNamelist());
                    this.returnedEvent = resolveSrcOrExpr(returnNode.getEvent(), returnNode.getEventExpr());
                    this.returnedMessage = resolveSrcOrExpr(returnNode.getMessage(), returnNode.getMessageExpr());
                    if (onComplete != null) {
                        onComplete.accept(FlowControl.returnSubdialog());
                    }
                    return;
                }
                case VxmlThrow throwNode -> {
                    String evName = resolveSrcOrExpr(throwNode.getEvent(), throwNode.getEventExpr());
                    String evMsg = resolveSrcOrExpr(throwNode.getMessage(), throwNode.getMessageExpr());
                    if (throwEvent(evName, evMsg)) {
                        if (onComplete != null) onComplete.accept(FlowControl.eventHandled());
                        return;
                    }
                    if (onComplete != null) onComplete.accept(FlowControl.exit());
                    return;
                }
                case VxmlSend sendNode -> {
                    String evName = resolveSrcOrExpr(sendNode.getEvent(), sendNode.getEventExpr());
                    StateMachineSession sm = this.flowStateMachine;
                    if (sm != null && !sm.isTerminated()) {
                        syncScopesToStateMachine(sm);
                        sm.send(evName, sendNode.getTarget(), sendNode.getTargetType(),
                                sendNode.getSendId(), sendNode.getDelay(), sendNode.getNamelist(), null);
                    } else if (evName != null && !evName.isBlank()) {
                        long delayMs = VxmlRecord.parseDuration(sendNode.getDelay(), 0L);
                        if (delayMs > 0) {
                            scheduler.schedule(() -> throwEvent(evName, ""), delayMs, TimeUnit.MILLISECONDS);
                        } else {
                            throwEvent(evName, "");
                        }
                    }
                }
                case VxmlCancel cancelNode -> {
                    StateMachineSession sm = this.flowStateMachine;
                    if (sm != null && cancelNode.getSendId() != null) {
                        sm.cancelScheduledEvent(cancelNode.getSendId());
                    }
                }
                case VxmlIf ifNode -> {
                    List<VxmlExecutable> branchExecs = resolveIfBranch(ifNode);
                    if (!branchExecs.isEmpty()) {
                        int nextIndex = i + 1;
                        executeExecutablesAsync(branchExecs, 0, branchFlow -> {
                            if (branchFlow.isExit() || branchFlow.isGoto() || branchFlow.isReturn() || branchFlow.isEventHandled()) {
                                if (onComplete != null) onComplete.accept(branchFlow);
                            } else {
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlForEach forEachNode -> {
                    List<Object> items = resolveIterable(eval(forEachNode.getArrayExpr()));
                    if (!items.isEmpty() && !forEachNode.getExecutables().isEmpty()) {
                        int nextIndex = i + 1;
                        executeForEachIteration(forEachNode, items, 0, loopFlow -> {
                            if (loopFlow.isExit() || loopFlow.isGoto() || loopFlow.isReturn() || loopFlow.isEventHandled()) {
                                if (onComplete != null) onComplete.accept(loopFlow);
                            } else {
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlPrompt prompt -> {
                    RenderedPrompt rendered = renderPromptsDetailed(List.of(prompt));
                    byte[] audio = rendered.audio();
                    if (audio.length > 0 && media != null) {
                        int nextIndex = i + 1;
                        setState(State.PLAYING_PROMPT);
                        playPromptWithMarks(rendered, prompt.isBargeIn(), () -> {
                            if (state != State.TERMINATED) {
                                setState(State.RUNNING);
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    } else if (!rendered.marks().isEmpty()) {
                        recordReachedMark(rendered.marks().get(rendered.marks().size() - 1));
                    }
                }
                case VxmlMediaElement mediaEl -> {
                    RenderedPrompt rendered = renderSingleContent(mediaEl);
                    byte[] audio = rendered.audio();
                    if (audio.length > 0 && media != null) {
                        int nextIndex = i + 1;
                        setState(State.PLAYING_PROMPT);
                        playPromptWithMarks(rendered, true, () -> {
                            if (state != State.TERMINATED) {
                                setState(State.RUNNING);
                                executeExecutablesAsync(executables, nextIndex, onComplete);
                            }
                        });
                        return;
                    }
                }
                case VxmlAudio _, VxmlCatch _, VxmlFilled _, VxmlNoInput _, VxmlNoMatch _, VxmlReprompt _, VxmlValue _ -> {
                    // handled structurally or via parent
                }
            }
        }

        if (onComplete != null) {
            onComplete.accept(FlowControl.continueFlow());
        }
    }

    private void executeForEachIteration(VxmlForEach node, List<Object> items, int itemIdx, Consumer<FlowControl> onLoopDone) {
        if (itemIdx >= items.size()) {
            if (onLoopDone != null) onLoopDone.accept(FlowControl.continueFlow());
            return;
        }
        Object itemVal = items.get(itemIdx);
        if (node.getItemName() != null && !node.getItemName().isBlank()) {
            dialogScope.put(node.getItemName(), itemVal != null ? itemVal : "");
        }
        executeExecutablesAsync(node.getExecutables(), 0, flow -> {
            if (flow.isExit() || flow.isGoto() || flow.isReturn() || flow.isEventHandled()) {
                if (onLoopDone != null) onLoopDone.accept(flow);
            } else {
                executeForEachIteration(node, items, itemIdx + 1, onLoopDone);
            }
        });
    }

    private String resolveGotoTarget(VxmlGoto gotoNode) {
        if (gotoNode.getNextItem() != null && !gotoNode.getNextItem().isBlank()) {
            return "nextitem:" + gotoNode.getNextItem();
        }
        if (gotoNode.getExprItem() != null && !gotoNode.getExprItem().isBlank()) {
            Object itemVal = eval(gotoNode.getExprItem());
            if (itemVal != null && !itemVal.toString().isBlank()) {
                return "nextitem:" + itemVal;
            }
        }
        if (gotoNode.getExpr() != null && !gotoNode.getExpr().isBlank()) {
            Object uriVal = eval(gotoNode.getExpr());
            if (uriVal != null) {
                return uriVal.toString();
            }
        }
        return gotoNode.getNext();
    }

    private void captureNamelistVariables(List<String> namelist) {
        if (namelist == null) return;
        for (String name : namelist) {
            Object val = lookupVariable(name);
            if (val != null) {
                exitVariables.put(name, val);
            }
        }
    }

    private Object lookupVariable(String name) {
        if (dialogScope.containsKey(name)) return dialogScope.get(name);
        if (documentScope.containsKey(name)) return documentScope.get(name);
        return sessionScope.get(name);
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

    // =========================================================================
    // Prompt, Mark, SSML, Media, and Parseq Rendering Engine (VXML 2.1 & 3.0)
    // =========================================================================

    private void playPromptWithMarks(RenderedPrompt rendered, boolean bargeIn, Runnable onFinished) {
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
            if (onFinished != null) {
                onFinished.run();
            }
        });
    }

    private void captureMarkOnBargeIn() {
        if (activePromptMarks == null || activePromptMarks.isEmpty()) {
            return;
        }
        long elapsedMs = Math.max(0L, clock.millis() - activePromptStartMs);
        PromptMark reached = activePromptMarks.get(0);
        for (PromptMark m : activePromptMarks) {
            if (m.offsetMs() <= elapsedMs) {
                reached = m;
            }
        }
        recordReachedMark(reached);
        activePromptMarks = List.of();
    }

    private void recordReachedMark(PromptMark mark) {
        lastResult.put("markname", mark.name());
        lastResult.put("marktime", mark.offsetMs());
        emit(VxmlTraceEvent.Type.MARK_REACHED, Map.of("name", mark.name(), "timeMs", mark.offsetMs()));
    }

    private RenderedPrompt renderPromptsDetailed(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) {
            return new RenderedPrompt(new byte[0], List.of());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<PromptMark> marks = new ArrayList<>();
        for (VxmlPrompt prompt : prompts) {
            if (!VxmlExpressionEvaluator.evaluateCondition(prompt.getCond(), dialogScope, documentScope, sessionScope)) {
                continue;
            }
            StringBuilder textBuffer = new StringBuilder();
            renderPromptContentList(prompt.getContents(), textBuffer, out, marks);
            flushTextBuffer(textBuffer, out);
        }
        return new RenderedPrompt(out.toByteArray(), marks);
    }

    private RenderedPrompt renderSingleContent(VxmlPromptContent content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<PromptMark> marks = new ArrayList<>();
        StringBuilder textBuffer = new StringBuilder();
        renderPromptContentList(List.of(content), textBuffer, out, marks);
        flushTextBuffer(textBuffer, out);
        return new RenderedPrompt(out.toByteArray(), marks);
    }

    private void renderPromptContentList(List<VxmlPromptContent> contents,
                                         StringBuilder textBuffer,
                                         ByteArrayOutputStream out,
                                         List<PromptMark> marks) {
        for (VxmlPromptContent content : contents) {
            switch (content) {
                case VxmlTextContent text -> textBuffer.append(text.getText());
                case VxmlValue value -> {
                    Object evaluated = eval(value.getExpr());
                    if (evaluated != null) {
                        textBuffer.append(evaluated);
                    }
                }
                case VxmlMark mark -> {
                    flushTextBuffer(textBuffer, out);
                    String markName = resolveSrcOrExpr(mark.getName(), mark.getNameExpr());
                    if (markName != null && !markName.isBlank()) {
                        long offsetMs = out.size() / VxmlAudioProcessor.BYTES_PER_MS;
                        marks.add(new PromptMark(markName, offsetMs));
                    }
                }
                case VxmlForEach forEach -> {
                    List<Object> items = resolveIterable(eval(forEach.getArrayExpr()));
                    for (Object item : items) {
                        if (forEach.getItemName() != null && !forEach.getItemName().isBlank()) {
                            dialogScope.put(forEach.getItemName(), item != null ? item : "");
                        }
                        renderPromptContentList(forEach.getPromptContents(), textBuffer, out, marks);
                    }
                }
                case VxmlAudio audio -> {
                    flushTextBuffer(textBuffer, out);
                    String src = resolveSrcOrExpr(audio.getSrc(), audio.getExpr());
                    boolean loaded = false;
                    if (src != null && !src.isBlank()) {
                        try {
                            if (isVideoUri(src, null)) {
                                handleVideoFile(src, null);
                                loaded = true;
                            } else {
                                byte[] pcm = audioLoader.loadAudio(src);
                                if (pcm != null && pcm.length > 0) {
                                    out.writeBytes(pcm);
                                    loaded = true;
                                }
                            }
                        } catch (Exception e) {
                            LOG.warn("Failed loading prompt audio '{}' for Call-ID: {}", src, callId);
                        }
                    }
                    if (!loaded && audio.getAlt() != null && !audio.getAlt().isBlank()) {
                        textBuffer.append(audio.getAlt());
                    }
                }
                case VxmlMediaElement mediaEl -> {
                    if (!VxmlExpressionEvaluator.evaluateCondition(mediaEl.getCond(), dialogScope, documentScope, sessionScope)) {
                        continue;
                    }
                    flushTextBuffer(textBuffer, out);
                    String src = resolveSrcOrExpr(mediaEl.getSrc(), mediaEl.getSrcExpr());
                    boolean loaded = false;
                    if (src != null && !src.isBlank()) {
                        try {
                            if (isVideoUri(src, mediaEl.getType())) {
                                handleVideoFile(src, mediaEl.getType());
                                loaded = true;
                            } else {
                                byte[] pcm = audioLoader.loadAudio(src);
                                if (pcm != null && pcm.length > 0) {
                                    pcm = VxmlAudioProcessor.applyClip(pcm, mediaEl.getClipBeginMs(), mediaEl.getClipEndMs());
                                    pcm = VxmlAudioProcessor.applyGainDb(pcm, mediaEl.getSoundLevelDb());
                                    pcm = VxmlAudioProcessor.applySpeed(pcm, mediaEl.getSpeed());
                                    pcm = VxmlAudioProcessor.applyRepeat(pcm, mediaEl.getRepeatCount());
                                    if (pcm.length > 0) {
                                        out.writeBytes(pcm);
                                        loaded = true;
                                    }
                                }
                            }
                        } catch (Exception e) {
                            LOG.warn("Failed loading VoiceXML 3.0 <media src='{}'> for Call-ID: {}", src, callId);
                        }
                    }
                    if (!loaded && !mediaEl.getFallbackContents().isEmpty()) {
                        renderPromptContentList(mediaEl.getFallbackContents(), textBuffer, out, marks);
                    }
                }
                case VxmlSeq seq -> {
                    if (!VxmlExpressionEvaluator.evaluateCondition(seq.getCond(), dialogScope, documentScope, sessionScope)) {
                        continue;
                    }
                    renderPromptContentList(seq.getChildren(), textBuffer, out, marks);
                }
                case VxmlPar par -> {
                    if (!VxmlExpressionEvaluator.evaluateCondition(par.getCond(), dialogScope, documentScope, sessionScope)) {
                        continue;
                    }
                    flushTextBuffer(textBuffer, out);
                    long baseOffsetMs = out.size() / VxmlAudioProcessor.BYTES_PER_MS;
                    List<byte[]> parallelTracks = new ArrayList<>();
                    for (VxmlPromptContent child : par.getChildren()) {
                        RenderedPrompt track = renderSingleContent(child);
                        if (track.audio().length > 0) {
                            parallelTracks.add(track.audio());
                        }
                        for (PromptMark m : track.marks()) {
                            marks.add(new PromptMark(m.name(), baseOffsetMs + m.offsetMs()));
                        }
                    }
                    byte[] mixed = VxmlAudioProcessor.mixPcmTracks(parallelTracks);
                    if (mixed.length > 0) {
                        out.writeBytes(mixed);
                    }
                }
                case VxmlSsml ssml -> renderSsmlElement(ssml, textBuffer, out, marks);
            }
        }
    }

    private void renderSsmlElement(VxmlSsml ssml,
                                   StringBuilder textBuffer,
                                   ByteArrayOutputStream out,
                                   List<PromptMark> marks) {
        switch (ssml.getTagName()) {
            case "break" -> {
                flushTextBuffer(textBuffer, out);
                long durationMs = VxmlAudioProcessor.parseBreakDurationMs(
                        ssml.getAttribute("time"), ssml.getAttribute("strength"));
                byte[] silence = VxmlAudioProcessor.generateSilenceMs(durationMs);
                if (silence.length > 0) {
                    out.writeBytes(silence);
                }
            }
            case "say-as" -> {
                String raw = collectPlainText(ssml.getChildren());
                textBuffer.append(VxmlAudioProcessor.formatSayAs(raw, ssml.getAttribute("interpret-as")));
            }
            case "sub" -> {
                String alias = ssml.getAttribute("alias");
                if (alias != null && !alias.isBlank()) {
                    textBuffer.append(alias);
                } else {
                    renderPromptContentList(ssml.getChildren(), textBuffer, out, marks);
                }
            }
            default -> renderPromptContentList(ssml.getChildren(), textBuffer, out, marks);
        }
    }

    private String collectPlainText(List<VxmlPromptContent> contents) {
        StringBuilder sb = new StringBuilder();
        for (VxmlPromptContent c : contents) {
            if (c instanceof VxmlTextContent t) {
                sb.append(t.getText());
            } else if (c instanceof VxmlValue v) {
                Object val = eval(v.getExpr());
                if (val != null) sb.append(val);
            } else if (c instanceof VxmlSsml s) {
                sb.append(collectPlainText(s.getChildren()));
            }
        }
        return sb.toString();
    }

    private void flushTextBuffer(StringBuilder textBuffer, ByteArrayOutputStream out) {
        if (textBuffer.length() > 0 && ttsClient != null) {
            String text = textBuffer.toString();
            byte[] pcm = ttsClient.synthesize(text, null, null).block(Duration.ofSeconds(10));
            if (pcm != null && pcm.length > 0) {
                out.writeBytes(pcm);
            }
            textBuffer.setLength(0);
        }
    }

    private boolean isVideoUri(String src, String explicitType) {
        if (explicitType != null && explicitType.toLowerCase().startsWith("video/")) {
            return true;
        }
        String lower = src.toLowerCase();
        return lower.endsWith(".3gp") || lower.endsWith(".mp4") || lower.endsWith(".webm");
    }

    private boolean isBargeInAllowed(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) return true;
        for (VxmlPrompt p : prompts) {
            if (!p.isBargeIn()) return false;
        }
        return true;
    }

    private long getPromptTimeout(List<VxmlPrompt> prompts) {
        if (prompts == null || prompts.isEmpty()) {
            String propTimeout = getProperty("timeout");
            return propTimeout != null ? VxmlRecord.parseDuration(propTimeout, 5000L) : 5000L;
        }
        return prompts.get(prompts.size() - 1).getTimeoutMs();
    }

    private void handleVideoFile(String src, String explicitType) {
        try {
            byte[] videoData = audioLoader.loadAudio(src);
            if (videoData != null && videoData.length > 0 && media != null) {
                String mimeType = explicitType != null && !explicitType.isBlank() ? explicitType : "video/3gpp";
                if (explicitType == null) {
                    if (src.endsWith(".webm")) {
                        mimeType = "video/webm";
                    } else if (src.endsWith(".mp4")) {
                        mimeType = "video/mp4";
                    }
                }
                media.showVideo(videoData, mimeType);
            }
        } catch (Exception e) {
            LOG.warn("Failed loading video '{}' for Call-ID: {}", src, callId, e);
        }
    }

    private String resolveSrcOrExpr(String staticVal, String exprVal) {
        if (exprVal != null && !exprVal.isBlank()) {
            Object evaluated = eval(exprVal);
            if (evaluated != null) {
                return evaluated.toString();
            }
        }
        return staticVal;
    }

    private List<Object> resolveIterable(Object value) {
        if (value == null) return List.of();
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        if (value instanceof Collection<?> col) {
            return new ArrayList<>(col);
        }
        if (value instanceof NodeList nl) {
            List<Object> result = new ArrayList<>(nl.getLength());
            for (int i = 0; i < nl.getLength(); i++) {
                result.add(nl.item(i));
            }
            return result;
        }
        if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            List<Object> result = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                result.add(Array.get(value, i));
            }
            return result;
        }
        if (value instanceof String s && !s.isBlank()) {
            return Arrays.stream(s.split(",")).map(String::trim).map(v -> (Object) v).toList();
        }
        return List.of(value);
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

    public void terminate() {
        if (!terminated.compareAndSet(false, true)) {
            return;
        }
        setState(State.TERMINATED);
        emit(VxmlTraceEvent.Type.SESSION_TERMINATED, Map.of());
        cancelNoInputTimer();
        cancelRecordingTimer();
        cancelSpeakerTimer();

        StateMachineSession sm = this.flowStateMachine;
        if (sm != null) {
            this.flowStateMachine = null;
            sm.terminate();
        }

        if (activeSubdialogSession != null) {
            activeSubdialogSession.terminate();
            activeSubdialogSession = null;
        }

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
        private Clock clock;
        private ScheduledExecutorService scheduler;
        private VxmlTraceListener traceListener;
        private VxmlTransferHandler transferHandler;
        private SpeakerVerificationClient speakerVerificationClient;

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

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder scheduler(ScheduledExecutorService scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        public Builder traceListener(VxmlTraceListener traceListener) {
            this.traceListener = traceListener;
            return this;
        }

        public Builder transferHandler(VxmlTransferHandler transferHandler) {
            this.transferHandler = transferHandler;
            return this;
        }

        public Builder speakerVerificationClient(SpeakerVerificationClient speakerVerificationClient) {
            this.speakerVerificationClient = speakerVerificationClient;
            return this;
        }

        public VxmlSession build() {
            VxmlSession session = new VxmlSession(callId, document, documentUri, documentLoader,
                    audioLoader, ttsClient, asrClient, media, onDialogComplete, clock, scheduler, traceListener);
            if (transferHandler != null) {
                session.setTransferHandler(transferHandler);
            }
            if (speakerVerificationClient != null) {
                session.setSpeakerVerificationClient(speakerVerificationClient);
            }
            return session;
        }
    }

    private record PromptMark(String name, long offsetMs) {}

    private record RenderedPrompt(byte[] audio, List<PromptMark> marks) {}

    /**
     * W3C VoiceXML 2.1 {@code application.lastresult$} shadow variable container supporting
     * both {@code application.lastresult$.utterance} and {@code application.lastresult$[0].utterance}.
     */
    private static final class LastResultMap extends ConcurrentHashMap<String, Object> {
        @Override
        public boolean containsKey(Object key) {
            if (Integer.valueOf(0).equals(key) || "0".equals(key)) {
                return true;
            }
            return super.containsKey(key);
        }

        @Override
        public Object get(Object key) {
            if (Integer.valueOf(0).equals(key) || "0".equals(key)) {
                return this;
            }
            return super.get(key);
        }
    }

    private static class FlowControl {
        private final boolean isExit;
        private final boolean isReturn;
        private final boolean isEventHandled;
        private final String gotoTarget;

        private FlowControl(boolean isExit, boolean isReturn, boolean isEventHandled, String gotoTarget) {
            this.isExit = isExit;
            this.isReturn = isReturn;
            this.isEventHandled = isEventHandled;
            this.gotoTarget = gotoTarget;
        }

        static FlowControl continueFlow() {
            return new FlowControl(false, false, false, null);
        }

        static FlowControl exit() {
            return new FlowControl(true, false, false, null);
        }

        static FlowControl returnSubdialog() {
            return new FlowControl(false, true, false, null);
        }

        static FlowControl eventHandled() {
            return new FlowControl(false, false, true, null);
        }

        static FlowControl gotoTarget(String target) {
            return new FlowControl(false, false, false, target);
        }

        boolean isExit() {
            return isExit;
        }

        boolean isReturn() {
            return isReturn;
        }

        boolean isEventHandled() {
            return isEventHandled;
        }

        boolean isGoto() {
            return gotoTarget != null;
        }

        String getGotoTarget() {
            return gotoTarget;
        }
    }
}
