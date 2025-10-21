package net.pilgrim.msml.engine;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.msml.model.MsmlCommand;
import net.pilgrim.msml.model.MsmlTarget;
import net.pilgrim.msml.model.moml.AudioSource;
import net.pilgrim.msml.model.moml.MomlDialog;
import net.pilgrim.msml.model.moml.MomlElement;
import net.pilgrim.msml.model.result.MsmlEvent;
import net.pilgrim.msml.model.result.MsmlResult;
import net.pilgrim.sip.rtp.media.AudioRecorder;
import net.pilgrim.sip.rtp.media.AudioRecording;
import net.pilgrim.sip.rtp.media.RtpMediaManager;
import net.pilgrim.sip.rtp.media.RtpMediaSession;
import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.RtpVxmlMedia;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.speech.ToneGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * High-performance, reactive media engine executing RFC 5707 MSML commands,
 * MOML dialog sequences, delegated VoiceXML dialogs, and multi-party conferences over {@link RtpMediaSession}.
 */
@Singleton
public class DefaultMsmlMediaEngine implements MsmlMediaEngine {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultMsmlMediaEngine.class);

    private final RtpMediaManager rtpMediaManager;
    private final MsmlConferenceManager conferenceManager;
    private final MsmlAudioLoader audioLoader;
    private final VxmlDocumentLoader vxmlDocumentLoader;
    private final ExecutorService dialogExecutor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("msml-worker-", 0).factory());

    private final Map<String, ActiveDialog> activeDialogs = new ConcurrentHashMap<>();
    private final List<Consumer<MsmlEvent>> eventListeners = new CopyOnWriteArrayList<>();

    public DefaultMsmlMediaEngine(RtpMediaManager rtpMediaManager,
                                  MsmlConferenceManager conferenceManager,
                                  @Nullable MsmlAudioLoader audioLoader) {
        this(rtpMediaManager, conferenceManager, audioLoader, null);
    }

    @Inject
    public DefaultMsmlMediaEngine(RtpMediaManager rtpMediaManager,
                                  MsmlConferenceManager conferenceManager,
                                  @Nullable MsmlAudioLoader audioLoader,
                                  @Nullable VxmlDocumentLoader vxmlDocumentLoader) {
        this.rtpMediaManager = Objects.requireNonNull(rtpMediaManager, "rtpMediaManager must not be null");
        this.conferenceManager = Objects.requireNonNull(conferenceManager, "conferenceManager must not be null");
        this.audioLoader = audioLoader != null ? audioLoader : new MsmlAudioLoader();
        this.vxmlDocumentLoader = vxmlDocumentLoader != null ? vxmlDocumentLoader : new VxmlDocumentLoader();

        // Forward conference events (e.g. msml.conf.nomedia)
        this.conferenceManager.addEventListener(this::notifyEvent);
    }

    @Override
    public CompletableFuture<MsmlResult> executeDialog(MsmlCommand.DialogStart command, RtpMediaSession session) {
        Objects.requireNonNull(command, "command must not be null");

        String dialogId = command.id() != null && !command.id().isBlank()
                ? command.id()
                : "dlg-" + UUID.randomUUID().toString().substring(0, 8);

        RtpMediaSession activeSession = session != null ? session : resolveSession(command.target());
        if (activeSession == null) {
            CompletableFuture<MsmlResult> failed = new CompletableFuture<>();
            failed.complete(MsmlResult.error(dialogId, 404, "No active media session for target: " + command.target()));
            return failed;
        }

        ActiveDialog dialog = new ActiveDialog(dialogId, command.target(), activeSession);
        activeDialogs.put(dialogId, dialog);

        // Execute dialog asynchronously
        CompletableFuture.runAsync(() -> {
            dialog.setWorkerThread(Thread.currentThread());
            try {
                if (command.isMoml() && command.momlDialog() != null) {
                    executeMomlDialog(dialog, command.momlDialog());
                } else if (command.isVoiceXml()) {
                    executeVoiceXmlDialog(dialog, command);
                } else {
                    dialog.complete(MsmlResult.ok(dialogId));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!dialog.isDone()) {
                    dialog.complete(MsmlResult.error(dialogId, 487, "Dialog interrupted"));
                }
            } catch (SecurityException se) {
                LOG.warn("Security policy blocked dialog {}: {}", dialogId, se.getMessage());
                dialog.complete(MsmlResult.error(dialogId, 403, "Forbidden: " + se.getMessage()));
            } catch (Throwable t) {
                LOG.error("Dialog {} failed execution", dialogId, t);
                dialog.complete(MsmlResult.error(dialogId, 500, "Dialog execution failed: " + t.getMessage()));
            } finally {
                dialog.setWorkerThread(null);
                activeDialogs.remove(dialogId);
            }
        }, dialogExecutor);

        return dialog.future();
    }

    @Override
    public void stopDialog(String dialogId) {
        if (dialogId == null) return;
        ActiveDialog dialog = activeDialogs.remove(dialogId);
        if (dialog != null) {
            dialog.cancel();
            LOG.info("Stopped active dialog: {}", dialogId);
        }
    }

    @Override
    public void disconnectConnection(String callId) {
        if (callId == null || callId.isBlank()) {
            return;
        }
        // Cancel every active dialog running on this connection (regardless of dialog ID format)
        for (Map.Entry<String, ActiveDialog> entry : List.copyOf(activeDialogs.entrySet())) {
            ActiveDialog d = entry.getValue();
            boolean matchesTarget = d.target() != null && callId.equals(d.target().id());
            boolean matchesSession = d.session() != null && callId.equals(d.session().getCallId());
            if (matchesTarget || matchesSession) {
                stopDialog(entry.getKey());
            }
        }
        conferenceManager.removeParticipantFromAllConferences(callId);
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        for (String id : List.copyOf(activeDialogs.keySet())) {
            stopDialog(id);
        }
        dialogExecutor.close();
    }

    @Override
    public MsmlResult createConference(MsmlCommand.CreateConference command) {
        return conferenceManager.createConference(command);
    }

    @Override
    public MsmlResult modifyConference(MsmlCommand.ModifyConference command) {
        return conferenceManager.modifyConference(command);
    }

    @Override
    public MsmlResult destroyConference(MsmlCommand.DestroyConference command) {
        return conferenceManager.destroyConference(command);
    }

    @Override
    public MsmlResult join(MsmlCommand.Join command) {
        RtpMediaSession session = resolveSession(command.id1());
        if (session == null) {
            session = resolveSession(command.id2());
        }
        return conferenceManager.join(command, session);
    }

    @Override
    public MsmlResult unjoin(MsmlCommand.Unjoin command) {
        RtpMediaSession session = resolveSession(command.id1());
        if (session == null) {
            session = resolveSession(command.id2());
        }
        return conferenceManager.unjoin(command, session);
    }

    @Override
    public MsmlResult audit(MsmlCommand.Audit command) {
        MsmlTarget target = command.target();
        if (target.isConference()) {
            boolean exists = conferenceManager.hasConference(target.id());
            return exists ? MsmlResult.ok(target.toString(), Map.of("state", "active"))
                          : MsmlResult.error(target.toString(), 404, "Conference not found");
        } else if (target.isConnection()) {
            boolean exists = rtpMediaManager.findSession(target.id()).isPresent();
            return exists ? MsmlResult.ok(target.toString(), Map.of("state", "connected"))
                          : MsmlResult.error(target.toString(), 404, "Connection not found");
        }
        return MsmlResult.ok(target.toString());
    }

    @Override
    public void addEventListener(Consumer<MsmlEvent> listener) {
        if (listener != null) {
            eventListeners.add(listener);
        }
    }

    @Override
    public void removeEventListener(Consumer<MsmlEvent> listener) {
        if (listener != null) {
            eventListeners.remove(listener);
        }
    }

    private void notifyEvent(MsmlEvent event) {
        for (Consumer<MsmlEvent> listener : eventListeners) {
            try {
                listener.accept(event);
            } catch (Throwable t) {
                LOG.warn("Error delivering MSML event {}: {}", event.name(), t.getMessage());
            }
        }
    }

    private RtpMediaSession resolveSession(MsmlTarget target) {
        if (target == null) return null;
        return rtpMediaManager.findSession(target.id()).orElse(null);
    }

    // =========================================================================
    // MOML Dialog Execution Engine
    // =========================================================================

    private void executeMomlDialog(ActiveDialog dialog, MomlDialog moml) throws Exception {
        for (MomlElement element : moml.elements()) {
            if (dialog.isCancelled()) {
                LOG.debug("Dialog {} cancelled, halting MOML execution", dialog.id());
                return;
            }

            switch (element) {
                case MomlElement.Play play -> executePlay(dialog, play);
                case MomlElement.Record record -> executeRecord(dialog, record);
                case MomlElement.Dtmf dtmf -> executeDtmf(dialog, dtmf);
                case MomlElement.Var var -> dialog.setVariable(var.name(), var.value());
                case MomlElement.Sleep sleep -> executeSleep(dialog, sleep);
                case MomlElement.Exit exit -> {
                    executeExit(dialog, exit);
                    return; // Terminate dialog on exit
                }
            }
        }

        // Implicit completion if reached end of dialog elements
        if (!dialog.isDone()) {
            Map<String, String> vars = dialog.getAllVariables();
            notifyEvent(MsmlEvent.dialogExit(dialog.id(), vars));
            dialog.complete(MsmlResult.ok(dialog.id(), vars));
        }
    }

    private void executePlay(ActiveDialog dialog, MomlElement.Play play) throws Exception {
        RtpMediaSession session = dialog.session();
        AtomicBoolean barged = new AtomicBoolean(false);
        AtomicReference<CompletableFuture<Void>> currentPlayFuture = new AtomicReference<>();
        Consumer<Character> bargeListener = null;

        if (play.barge()) {
            bargeListener = digit -> {
                barged.set(true);
                session.stopAudio();
                // Complete playFuture immediately so executePlay does not block until the 60s timeout
                CompletableFuture<Void> pending = currentPlayFuture.get();
                if (pending != null) {
                    pending.complete(null);
                }
                LOG.debug("Dialog {} audio playback barged in with DTMF digit: {}", dialog.id(), digit);
            };
            session.addDtmfListener(bargeListener);
        }

        try {
            for (AudioSource source : play.sources()) {
                if (dialog.isCancelled() || barged.get()) break;

                byte[] audio = audioLoader.loadAudio(source.uri());
                if (audio.length == 0) continue;

                CompletableFuture<Void> playFuture = new CompletableFuture<>();
                currentPlayFuture.set(playFuture);
                dialog.setActiveWait(playFuture);

                if (dialog.isCancelled() || barged.get()) {
                    playFuture.complete(null);
                    break;
                }

                session.playAudio(audio, () -> playFuture.complete(null));
                if (dialog.isCancelled() || barged.get()) {
                    session.stopAudio();
                    playFuture.complete(null);
                }

                try {
                    playFuture.get(60, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    session.stopAudio();
                } catch (CancellationException e) {
                    session.stopAudio();
                    break;
                } finally {
                    currentPlayFuture.compareAndSet(playFuture, null);
                    dialog.clearActiveWait(playFuture);
                }
            }
        } finally {
            if (bargeListener != null) {
                session.removeDtmfListener(bargeListener);
            }
        }

        if (!dialog.isCancelled()) {
            notifyEvent(MsmlEvent.playComplete(dialog.id()));
        }
    }

    private void executeRecord(ActiveDialog dialog, MomlElement.Record record) throws Exception {
        RtpMediaSession session = dialog.session();
        if (record.dest() != null) {
            MsmlAudioLoader.validateWriteUri(record.dest());
        }

        // 1. Play beep if requested
        if (record.beep() && !dialog.isCancelled()) {
            byte[] beepAudio = ToneGenerator.generateTone(1000, 200);
            CompletableFuture<Void> beepFuture = new CompletableFuture<>();
            dialog.setActiveWait(beepFuture);
            session.playAudio(beepAudio, () -> beepFuture.complete(null));
            try {
                beepFuture.get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            } finally {
                dialog.clearActiveWait(beepFuture);
            }
        }

        if (dialog.isCancelled()) return;

        // 2. Start audio recording
        CompletableFuture<String> recordCompleteFuture = new CompletableFuture<>();
        dialog.setActiveWait(recordCompleteFuture);
        String termChar = record.termChar() != null ? record.termChar() : "#";

        Consumer<Character> termCharListener = digit -> {
            if (String.valueOf(digit).equals(termChar)) {
                recordCompleteFuture.complete(termChar);
            }
        };
        session.addDtmfListener(termCharListener);

        session.startRecording(AudioRecorder.DirectionFilter.INBOUND_ONLY, record.maxTime().toMillis());

        // 3. Wait for termination character or maximum duration
        String terminatedBy = termChar;
        try {
            terminatedBy = recordCompleteFuture.get(record.maxTime().toMillis() + 500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            terminatedBy = "maxtime";
        } catch (CancellationException e) {
            terminatedBy = "cancelled";
        } finally {
            session.removeDtmfListener(termCharListener);
            dialog.clearActiveWait(recordCompleteFuture);
        }

        AudioRecording recording = session.stopRecording();
        long byteCount = 0;
        String destStr = record.dest() != null ? record.dest().toString() : "";

        if (recording != null) {
            byteCount = recording.getPcmData().length;
            if (record.dest() != null && !dialog.isCancelled()) {
                saveRecording(record.dest(), recording);
            }
        }

        dialog.setVariable("rec_bytes", String.valueOf(byteCount));
        dialog.setVariable("rec_termchar", terminatedBy);

        if (!dialog.isCancelled()) {
            notifyEvent(MsmlEvent.recordComplete(dialog.id(), destStr, byteCount, terminatedBy));
        }
    }

    private void saveRecording(URI dest, AudioRecording recording) {
        try {
            audioLoader.saveAudio(dest, recording.toWavBytes(), "audio/wav");
            LOG.info("Persisted audio recording to destination URI: {}", dest);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            LOG.warn("Failed saving audio recording to {}: {}", dest, e.getMessage());
        }
    }

    private void executeDtmf(ActiveDialog dialog, MomlElement.Dtmf dtmf) throws Exception {
        RtpMediaSession session = dialog.session();
        Object collectedLock = new Object();
        StringBuilder collected = new StringBuilder();
        CompletableFuture<String> dtmfFuture = new CompletableFuture<>();
        dialog.setActiveWait(dtmfFuture);

        Consumer<Character> listener = digit -> {
            String d = String.valueOf(digit);
            synchronized (collectedLock) {
                if (dtmf.pattern().returnKey() != null && d.equals(dtmf.pattern().returnKey())) {
                    dtmfFuture.complete(collected.toString());
                    return;
                }
                if (dtmf.pattern().cancelKey() != null && d.equals(dtmf.pattern().cancelKey())) {
                    collected.setLength(0);
                    dtmfFuture.complete("");
                    return;
                }
                collected.append(digit);
                if (collected.length() >= dtmf.pattern().maxDigits()) {
                    dtmfFuture.complete(collected.toString());
                }
            }
        };

        session.addDtmfListener(listener);
        try {
            long timeoutMs = dtmf.fdt().toMillis() > 0 ? dtmf.fdt().toMillis() : 5000;
            String result = dtmfFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
            dialog.setVariable("dtmf_digits", result);
            notifyEvent(MsmlEvent.dtmfMatch(dialog.id(), result));
        } catch (TimeoutException e) {
            String partial;
            synchronized (collectedLock) {
                partial = collected.toString();
            }
            dialog.setVariable("dtmf_digits", partial);
            notifyEvent(MsmlEvent.dtmfMatch(dialog.id(), partial));
        } catch (CancellationException ignored) {
        } finally {
            session.removeDtmfListener(listener);
            dialog.clearActiveWait(dtmfFuture);
        }
    }

    private void executeSleep(ActiveDialog dialog, MomlElement.Sleep sleep) throws Exception {
        if (!sleep.duration().isZero() && !dialog.isCancelled()) {
            Thread.sleep(sleep.duration().toMillis());
        }
    }

    private void executeExit(ActiveDialog dialog, MomlElement.Exit exit) {
        Map<String, String> returnVars = new LinkedHashMap<>();
        if (exit.nameList() != null && !exit.nameList().isBlank()) {
            for (String name : exit.nameList().trim().split("\\s+")) {
                String val = dialog.getVariable(name);
                if (val != null) {
                    returnVars.put(name, val);
                }
            }
        } else {
            returnVars.putAll(dialog.getAllVariables());
        }

        notifyEvent(MsmlEvent.dialogExit(dialog.id(), returnVars));
        dialog.complete(MsmlResult.ok(dialog.id(), returnVars));
    }

    private void executeVoiceXmlDialog(ActiveDialog dialog, MsmlCommand.DialogStart command) throws Exception {
        String sourceUri;
        if (command.inlineVxml() != null && !command.inlineVxml().isBlank()) {
            sourceUri = "inline:" + command.inlineVxml();
        } else if (command.vxmlUrl() != null && !command.vxmlUrl().isBlank()) {
            sourceUri = command.vxmlUrl();
        } else {
            dialog.complete(MsmlResult.error(dialog.id(), 400, "VoiceXML dialogstart requires src attribute or inline <vxml>"));
            return;
        }

        LOG.info("Executing VoiceXML dialog {} from source {}", dialog.id(),
                sourceUri.startsWith("inline:") ? "inline:<vxml>" : sourceUri);

        VxmlDocument vxmlDoc = vxmlDocumentLoader.loadDocument(sourceUri);
        CompletableFuture<Void> vxmlDone = new CompletableFuture<>();
        dialog.setActiveWait(vxmlDone);

        RtpVxmlMedia vxmlMedia = new RtpVxmlMedia(dialog.session());
        VxmlSession vxmlSession = VxmlSession.builder()
                .callId(dialog.id())
                .document(vxmlDoc)
                .documentUri(sourceUri)
                .documentLoader(vxmlDocumentLoader)
                .media(vxmlMedia)
                .onDialogComplete(() -> vxmlDone.complete(null))
                .build();
        dialog.setOnCancel(() -> {
            vxmlMedia.stopAudio();
            vxmlSession.terminate();
        });

        try {
            vxmlSession.start();
            vxmlDone.get(60, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            vxmlMedia.stopAudio();
            vxmlSession.terminate();
            dialog.complete(MsmlResult.error(dialog.id(), 408, "VoiceXML dialog timed out"));
            return;
        } catch (CancellationException ignored) {
            return;
        } finally {
            vxmlMedia.stopAudio();
            dialog.clearActiveWait(vxmlDone);
        }

        if (!dialog.isDone()) {
            Map<String, String> vars = new LinkedHashMap<>();
            vars.put("status", "vxml_completed");
            notifyEvent(MsmlEvent.dialogExit(dialog.id(), vars));
            dialog.complete(MsmlResult.ok(dialog.id(), vars));
        }
    }

    // =========================================================================
    // Active Dialog Context
    // =========================================================================

    private static final class ActiveDialog {
        private final String id;
        private final MsmlTarget target;
        private final RtpMediaSession session;
        private final CompletableFuture<MsmlResult> future = new CompletableFuture<>();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Map<String, String> variables = new ConcurrentHashMap<>();
        private final AtomicReference<CompletableFuture<?>> activeWait = new AtomicReference<>();
        private final AtomicReference<Runnable> onCancel = new AtomicReference<>();
        private volatile Thread workerThread;

        public ActiveDialog(String id, MsmlTarget target, RtpMediaSession session) {
            this.id = id;
            this.target = target;
            this.session = session;
        }

        public String id() {
            return id;
        }

        public MsmlTarget target() {
            return target;
        }

        public RtpMediaSession session() {
            return session;
        }

        public CompletableFuture<MsmlResult> future() {
            return future;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public boolean isDone() {
            return future.isDone();
        }

        public void setWorkerThread(Thread workerThread) {
            this.workerThread = workerThread;
        }

        public void setActiveWait(CompletableFuture<?> waitFuture) {
            activeWait.set(waitFuture);
            if (cancelled.get() && waitFuture != null) {
                waitFuture.cancel(true);
            }
        }

        public void clearActiveWait(CompletableFuture<?> waitFuture) {
            activeWait.compareAndSet(waitFuture, null);
        }

        public void setOnCancel(Runnable hook) {
            onCancel.set(hook);
            if (cancelled.get() && hook != null) {
                hook.run();
            }
        }

        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                session.stopAudio();
                session.stopRecording();
                Runnable hook = onCancel.getAndSet(null);
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Throwable ignored) {}
                }
                CompletableFuture<?> waitFuture = activeWait.getAndSet(null);
                if (waitFuture != null) {
                    waitFuture.cancel(true);
                }
                Thread wt = workerThread;
                if (wt != null) {
                    wt.interrupt();
                }
                future.complete(MsmlResult.error(id, 487, "Dialog cancelled by user"));
            }
        }

        public void complete(MsmlResult result) {
            future.complete(result);
        }

        public void setVariable(String name, String value) {
            if (name != null && value != null) {
                variables.put(name, value);
            }
        }

        public String getVariable(String name) {
            return variables.get(name);
        }

        public Map<String, String> getAllVariables() {
            return Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        }
    }
}
