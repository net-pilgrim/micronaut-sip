package net.pilgrim.vxml.runtime;

import net.pilgrim.vxml.ast.*;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.SpeakerVerificationClient;
import net.pilgrim.vxml.speech.ToneGenerator;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

/**
 * Coordinates lifecycle execution of non-field interactive VoiceXML form items:
 * {@code <record>}, {@code <subdialog>}, {@code <transfer>}, and VoiceXML 3.0 {@code <speaker>}.
 */
final class VxmlItemCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlItemCoordinator.class);
    private static final Duration SPEAKER_VERIFICATION_TIMEOUT = Duration.ofSeconds(10);

    interface Host {
        String getCallId();
        VxmlDocument getCurrentDoc();
        String getCurrentDocUri();
        VxmlSession.State getState();
        void setState(VxmlSession.State newState);
        VxmlMedia getMedia();
        Clock getClock();
        ScheduledExecutorService getScheduler();
        VxmlTraceListener getTraceListener();
        VxmlTransferHandler getTransferHandler();
        SpeakerVerificationClient getSpeakerVerificationClient();
        void clearActiveField();
        void reattachMediaListeners();
        void emit(VxmlTraceEvent.Type type, Map<String, Object> attrs);
        boolean throwEvent(String eventName, String message);
        void executeFilled(List<VxmlExecutable> executables, Runnable onContinue);
        void renderPromptAsync(Mono<VxmlPromptRenderer.RenderedPrompt> mono, Consumer<VxmlPromptRenderer.RenderedPrompt> onRendered);
        void playPromptWithMarks(VxmlPromptRenderer.RenderedPrompt rendered, boolean bargeIn, Runnable onFinished);
        void runFia();
        void terminate();
    }

    private final Host host;
    private final Object sessionLock;
    private final VxmlScopeManager scopes;
    private final VxmlPromptRenderer promptRenderer;
    private final VxmlLifecycleResources resources;
    private final VxmlDocumentLoader documentLoader;
    private final VxmlAudioLoader audioLoader;
    private final TtsClient ttsClient;
    private final AsrClient asrClient;

    private VxmlRecord activeRecord;
    private VxmlTransfer activeTransfer;
    private VxmlSubdialog activeSubdialog;
    private VxmlSession activeSubdialogSession;
    private VxmlSpeaker activeSpeaker;
    private final ByteArrayOutputStream speakerAudioBuffer = new ByteArrayOutputStream();
    private long recordingStartTime;

    VxmlItemCoordinator(Host host,
                        Object sessionLock,
                        VxmlScopeManager scopes,
                        VxmlPromptRenderer promptRenderer,
                        VxmlLifecycleResources resources,
                        VxmlDocumentLoader documentLoader,
                        VxmlAudioLoader audioLoader,
                        TtsClient ttsClient,
                        AsrClient asrClient) {
        this.host = host;
        this.sessionLock = sessionLock;
        this.scopes = scopes;
        this.promptRenderer = promptRenderer;
        this.resources = resources;
        this.documentLoader = documentLoader;
        this.audioLoader = audioLoader;
        this.ttsClient = ttsClient;
        this.asrClient = asrClient;
    }

    VxmlRecord getActiveRecord() { return activeRecord; }
    VxmlTransfer getActiveTransfer() { return activeTransfer; }
    VxmlSubdialog getActiveSubdialog() { return activeSubdialog; }
    VxmlSession getActiveSubdialogSession() { return activeSubdialogSession; }
    VxmlSpeaker getActiveSpeaker() { return activeSpeaker; }

    void clearActiveItems() {
        this.activeRecord = null;
        this.activeTransfer = null;
        this.activeSubdialog = null;
        this.activeSpeaker = null;
    }

    void clearNonFieldItems() {
        this.activeRecord = null;
        this.activeTransfer = null;
        this.activeSpeaker = null;
    }

    VxmlSession detachSubdialogForTermination() {
        VxmlSession sub = this.activeSubdialogSession;
        this.activeSubdialogSession = null;
        return sub;
    }

    void appendSpeakerAudio(byte[] pcmAudio) {
        int remaining = VxmlAudioProcessor.MAX_AUDIO_BYTES - speakerAudioBuffer.size();
        if (remaining > 0) {
            speakerAudioBuffer.write(pcmAudio, 0, Math.min(pcmAudio.length, remaining));
        }
    }

    // --- <record> ---

    void enterRecord(VxmlRecord record) {
        activeRecord = record;
        host.clearActiveField();
        activeTransfer = null;
        activeSpeaker = null;

        boolean bargeIn = VxmlPromptRenderer.isBargeInAllowed(record.getPrompts());
        host.renderPromptAsync(promptRenderer.renderPrompts(record.getPrompts()), rendered -> {
            if (activeRecord != record) return;
            if (rendered.audio().length > 0 && host.getMedia() != null) {
                host.setState(VxmlSession.State.RUNNING);
                host.playPromptWithMarks(rendered, bargeIn, () -> startRecordPhase(record));
            } else {
                startRecordPhase(record);
            }
        });
    }

    private void startRecordPhase(VxmlRecord record) {
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            VxmlMedia media = host.getMedia();
            if (record.isBeep() && media != null) {
                byte[] beep = ToneGenerator.generateTone(1000, 500);
                media.playAudio(beep, false, () -> beginRecording(record));
            } else {
                beginRecording(record);
            }
        }
    }

    void beginRecording(VxmlRecord record) {
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            host.setState(VxmlSession.State.RECORDING);
            recordingStartTime = host.getClock().millis();
            if (host.getMedia() != null) {
                host.getMedia().startRecording();
            }

            long maxtimeMs = record.getMaxtimeMs();
            host.emit(VxmlTraceEvent.Type.RECORD_START, Map.of(
                    "name", record.getName() != null ? record.getName() : "",
                    "maxtimeMs", maxtimeMs));
            resources.scheduleRecording(() -> onRecordFinished(null), maxtimeMs);
        }
    }

    void onRecordFinished(Character termChar) {
        synchronized (sessionLock) {
            if (activeRecord == null || host.getState() != VxmlSession.State.RECORDING) return;
            resources.cancelRecording();

            VxmlRecord record = activeRecord;
            activeRecord = null;

            byte[] recordedBytes = (host.getMedia() != null) ? host.getMedia().stopRecording() : new byte[0];
            long durationMs = Math.max(0, host.getClock().millis() - recordingStartTime);
            String termCharStr = termChar != null ? String.valueOf(termChar) : "";

            scopes.dialogScope().put(record.getName(), recordedBytes);
            scopes.dialogScope().put(record.getName() + "$.termchar", termCharStr);
            scopes.dialogScope().put(record.getName() + "$.duration", durationMs);
            scopes.dialogScope().put(record.getName() + "$.size", recordedBytes.length);
            host.emit(VxmlTraceEvent.Type.RECORD_END, Map.of(
                    "name", record.getName() != null ? record.getName() : "",
                    "bytes", recordedBytes.length,
                    "durationMs", durationMs,
                    "termChar", termCharStr));

            LOG.info("VoiceXML <record name='{}'> completed (bytes: {}, termchar: '{}') for Call-ID: {}",
                    record.getName(), recordedBytes.length, termChar != null ? termChar : "none", host.getCallId());

            if (record.getFilled() != null) {
                host.executeFilled(record.getFilled().getExecutables(), () -> {
                    host.setState(VxmlSession.State.RUNNING);
                    host.runFia();
                });
                return;
            }

            host.setState(VxmlSession.State.RUNNING);
            host.runFia();
        }
    }

    // --- <subdialog> ---

    void enterSubdialog(VxmlSubdialog subdialog) {
        activeSubdialog = subdialog;
        host.clearActiveField();

        String rawSrc = scopes.resolveSrcOrExpr(subdialog.getSrc(), subdialog.getSrcExpr());
        if (rawSrc == null || rawSrc.isBlank()) {
            host.throwEvent("error.semantic", "Subdialog missing src/srcexpr");
            return;
        }

        host.emit(VxmlTraceEvent.Type.SUBDIALOG_START, Map.of("name", subdialog.getName(), "src", rawSrc));

        try {
            VxmlDocument currentDoc = host.getCurrentDoc();
            VxmlDocument subDoc;
            String subUri;
            if (rawSrc.startsWith("#")) {
                Optional<VxmlForm> targetForm = currentDoc.findForm(rawSrc);
                if (targetForm.isEmpty()) {
                    host.throwEvent("error.badfetch", "Subdialog fragment not found: " + rawSrc);
                    return;
                }
                subDoc = new VxmlDocument(currentDoc.getVersion(), currentDoc.getXmlns(), currentDoc.getProfile(),
                        currentDoc.getVars(), List.of(targetForm.get()),
                        currentDoc.getProperties(), List.of(), List.of(), currentDoc.getCatches(), List.of(), null);
                subUri = host.getCurrentDocUri();
            } else {
                subUri = documentLoader.resolveUri(host.getCurrentDocUri(), rawSrc);
                subDoc = documentLoader.loadDocument(subUri);
            }

            VxmlSession child = new VxmlSession(
                    host.getCallId() + ":sub:" + subdialog.getName(),
                    subDoc,
                    subUri,
                    documentLoader,
                    audioLoader,
                    ttsClient,
                    asrClient,
                    host.getMedia(),
                    () -> onSubdialogComplete(subdialog),
                    host.getClock(),
                    host.getScheduler(),
                    host.getTraceListener()
            );
            child.setTransferHandler(host.getTransferHandler());
            child.setSpeakerVerificationClient(host.getSpeakerVerificationClient());
            host.reattachMediaListeners();

            for (VxmlParam param : subdialog.getParams()) {
                Object val = param.getExpr() != null ? scopes.eval(param.getExpr()) : param.getValue();
                child.setSessionVariable(param.getName(), val);
            }
            for (String varName : subdialog.getNamelist()) {
                Object val = scopes.lookupVariable(varName);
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
            host.throwEvent("error.badfetch", e.getMessage());
        }
    }

    private void onSubdialogComplete(VxmlSubdialog subdialog) {
        synchronized (sessionLock) {
            VxmlSession child = this.activeSubdialogSession;
            this.activeSubdialogSession = null;
            this.activeSubdialog = null;
            if (host.getState() == VxmlSession.State.TERMINATED || child == null) {
                return;
            }

            host.reattachMediaListeners();
            host.emit(VxmlTraceEvent.Type.SUBDIALOG_END, Map.of("name", subdialog.getName()));

            if (child.getReturnedEvent() != null && !child.getReturnedEvent().isBlank()) {
                host.throwEvent(child.getReturnedEvent(), child.getReturnedMessage());
                return;
            }

            scopes.dialogScope().put(subdialog.getName(), new LinkedHashMap<>(child.getExitVariables()));
            if (subdialog.getFilled() != null) {
                host.executeFilled(subdialog.getFilled().getExecutables(), host::runFia);
                return;
            }
            host.runFia();
        }
    }

    // --- <transfer> ---

    void enterTransfer(VxmlTransfer transfer) {
        activeTransfer = transfer;
        host.clearActiveField();

        String dest = scopes.resolveSrcOrExpr(transfer.getDest(), transfer.getDestExpr());
        String aai = scopes.resolveSrcOrExpr(transfer.getAai(), transfer.getAaiExpr());

        Runnable invokeTransfer = () -> {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            if (dest == null || dest.isBlank()) {
                activeTransfer = null;
                host.throwEvent("error.connection.baddestination", "Transfer destination is blank");
                return;
            }

            VxmlTransferHandler.TransferRequest req = new VxmlTransferHandler.TransferRequest(
                    host.getCallId(), dest, transfer.getType(), transfer.getConnectTimeoutMs(), transfer.getMaxTimeMs(), aai
            );
            VxmlTransferHandler.TransferResult result = host.getTransferHandler().execute(req);
            if (result == null) {
                result = VxmlTransferHandler.TransferResult.completed("unknown", 0L);
            }

            host.emit(VxmlTraceEvent.Type.TRANSFER, Map.of(
                    "name", transfer.getName(),
                    "dest", dest,
                    "type", transfer.getType().name(),
                    "outcome", result.outcome() != null ? result.outcome() : ""));

            if (result.isError()) {
                String errEvent = result.errorEvent();
                host.throwEvent(errEvent, "Transfer failed: " + errEvent);
                activeTransfer = null;
                return;
            }

            scopes.dialogScope().put(transfer.getName(), result.outcome());
            scopes.dialogScope().put(transfer.getName() + "$.duration", result.durationMs());
            if (transfer.getType() == VxmlTransfer.Type.BLIND) {
                activeTransfer = null;
                if (!host.throwEvent("connection.disconnect.transfer", "Blind transfer completed")) {
                    host.terminate();
                }
                return;
            }

            if (result.utterance() != null) {
                scopes.dialogScope().put(transfer.getName() + "$.utterance", result.utterance());
            }
            if (result.inputMode() != null) {
                scopes.dialogScope().put(transfer.getName() + "$.inputmode", result.inputMode());
            }
            activeTransfer = null;

            if (transfer.getFilled() != null) {
                host.executeFilled(transfer.getFilled().getExecutables(), host::runFia);
                return;
            }
            host.runFia();
        };

        host.renderPromptAsync(promptRenderer.renderPrompts(transfer.getPrompts()), rendered -> {
            if (activeTransfer != transfer) return;
            if (rendered.audio().length > 0 && host.getMedia() != null) {
                host.setState(VxmlSession.State.PLAYING_PROMPT);
                host.playPromptWithMarks(rendered, VxmlPromptRenderer.isBargeInAllowed(transfer.getPrompts()), invokeTransfer);
            } else {
                invokeTransfer.run();
            }
        });
    }

    // --- <speaker> (VoiceXML 3.0 SIV) ---

    void enterSpeaker(VxmlSpeaker speaker) {
        activeSpeaker = speaker;
        host.clearActiveField();
        speakerAudioBuffer.reset();

        Runnable beginVerificationCapture = () -> {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            VxmlMedia media = host.getMedia();
            if (speaker.isBeep() && media != null) {
                byte[] beep = ToneGenerator.generateTone(1000, 300);
                media.playAudio(beep, false, () -> startSpeakerCapture(speaker));
            } else {
                startSpeakerCapture(speaker);
            }
        };

        host.renderPromptAsync(promptRenderer.renderPrompts(speaker.getPrompts()), rendered -> {
            if (activeSpeaker != speaker) return;
            if (rendered.audio().length > 0 && host.getMedia() != null) {
                host.setState(VxmlSession.State.PLAYING_PROMPT);
                host.playPromptWithMarks(rendered, VxmlPromptRenderer.isBargeInAllowed(speaker.getPrompts()), beginVerificationCapture);
            } else {
                beginVerificationCapture.run();
            }
        });
    }

    private void startSpeakerCapture(VxmlSpeaker speaker) {
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            host.setState(VxmlSession.State.VERIFYING_SPEAKER);
            if (host.getMedia() != null) {
                host.getMedia().startRecording();
            }
            resources.scheduleSpeaker(this::onSpeakerCaptureComplete, speaker.getMaxtimeMs());
        }
    }

    void onSpeakerCaptureComplete() {
        final VxmlSpeaker speaker;
        final byte[] captured;
        final String claimant;
        synchronized (sessionLock) {
            if (activeSpeaker == null || host.getState() != VxmlSession.State.VERIFYING_SPEAKER) {
                return;
            }
            resources.cancelSpeaker();
            speaker = activeSpeaker;
            activeSpeaker = null;

            VxmlMedia media = host.getMedia();
            byte[] recorded = (media != null && media.isRecording()) ? media.stopRecording() : new byte[0];
            captured = recorded.length > 0 ? recorded : speakerAudioBuffer.toByteArray();
            speakerAudioBuffer.reset();
            claimant = scopes.resolveSrcOrExpr(speaker.getClaimant(), speaker.getClaimantExpr());
        }

        Mono<SpeakerVerificationClient.SpeakerVerificationResult> resultMono;
        try {
            resultMono = host.getSpeakerVerificationClient()
                    .process(captured, speaker.getMode(), claimant, speaker.getThreshold());
        } catch (Exception e) {
            handleSpeakerVerificationError(e);
            return;
        }

        if (resultMono == null) {
            completeSpeakerVerification(speaker, claimant,
                    SpeakerVerificationClient.SpeakerVerificationResult.rejected(claimant, 0.0));
            return;
        }

        resources.subscribeTracked(
                resultMono
                        .timeout(SPEAKER_VERIFICATION_TIMEOUT)
                        .defaultIfEmpty(SpeakerVerificationClient.SpeakerVerificationResult.rejected(claimant, 0.0)),
                res -> completeSpeakerVerification(speaker, claimant, res),
                this::handleSpeakerVerificationError
        );
    }

    private void completeSpeakerVerification(VxmlSpeaker speaker,
                                             String claimant,
                                             SpeakerVerificationClient.SpeakerVerificationResult res) {
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            SpeakerVerificationClient.SpeakerVerificationResult safeRes =
                    res != null ? res : SpeakerVerificationClient.SpeakerVerificationResult.rejected(claimant, 0.0);

            scopes.dialogScope().put(speaker.getName(), safeRes.decision());
            scopes.dialogScope().put(speaker.getName() + "$.decision", safeRes.decision());
            scopes.dialogScope().put(speaker.getName() + "$.score", safeRes.score());
            scopes.dialogScope().put(speaker.getName() + "$.claimant", safeRes.claimant() != null ? safeRes.claimant() : "");

            host.emit(VxmlTraceEvent.Type.SPEAKER_VERIFICATION, Map.of(
                    "name", speaker.getName(),
                    "mode", speaker.getMode().name(),
                    "decision", safeRes.decision(),
                    "score", safeRes.score(),
                    "claimant", safeRes.claimant() != null ? safeRes.claimant() : ""));

            if (speaker.getFilled() != null) {
                host.executeFilled(speaker.getFilled().getExecutables(), () -> {
                    host.setState(VxmlSession.State.RUNNING);
                    host.runFia();
                });
                return;
            }
            host.setState(VxmlSession.State.RUNNING);
            host.runFia();
        }
    }

    private void handleSpeakerVerificationError(Throwable e) {
        synchronized (sessionLock) {
            if (host.getState() == VxmlSession.State.TERMINATED) return;
            LOG.warn("Speaker verification failed for Call-ID {}: {}", host.getCallId(), e.getMessage());
            host.throwEvent("error.speaker", e.getMessage());
        }
    }
}
