package net.pilgrim.ccxml.bridge;

import net.pilgrim.ccxml.runtime.CcxmlEvent;
import net.pilgrim.vxml.ast.VxmlDocument;
import net.pilgrim.vxml.loader.DefaultVxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlAudioLoader;
import net.pilgrim.vxml.loader.VxmlDocumentLoader;
import net.pilgrim.vxml.media.VxmlMedia;
import net.pilgrim.vxml.parser.VxmlParser;
import net.pilgrim.vxml.runtime.VxmlSession;
import net.pilgrim.vxml.speech.AsrClient;
import net.pilgrim.vxml.speech.DefaultAsrClient;
import net.pilgrim.vxml.speech.DefaultTtsClient;
import net.pilgrim.vxml.speech.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * DialogBridge implementation binding CCXML dialog execution directly to
 * micronaut-vxml's VxmlSession engine.
 */
public class VxmlDialogBridge implements DialogBridge {

    private static final Logger LOG = LoggerFactory.getLogger(VxmlDialogBridge.class);
    public static final int MAX_PREPARED_DIALOGS = 256;

    private final VxmlParser vxmlParser = new VxmlParser();
    private final VxmlDocumentLoader documentLoader;
    private final VxmlAudioLoader audioLoader;
    private final TtsClient ttsClient;
    private final AsrClient asrClient;
    private volatile Function<String, VxmlMedia> mediaFactory;

    private final Map<String, VxmlDocument> preparedDialogs = new ConcurrentHashMap<>();
    private final Queue<String> preparedDialogOrder = new ConcurrentLinkedQueue<>();
    private final Map<String, VxmlSession> activeSessions = new ConcurrentHashMap<>();

    private Consumer<CcxmlEvent> eventSink;

    public VxmlDialogBridge() {
        this(new VxmlDocumentLoader(), new DefaultVxmlAudioLoader(), new DefaultTtsClient(), new DefaultAsrClient(), null);
    }

    public VxmlDialogBridge(VxmlDocumentLoader documentLoader,
                            VxmlAudioLoader audioLoader,
                            TtsClient ttsClient,
                            AsrClient asrClient) {
        this(documentLoader, audioLoader, ttsClient, asrClient, null);
    }

    public VxmlDialogBridge(VxmlDocumentLoader documentLoader,
                            VxmlAudioLoader audioLoader,
                            TtsClient ttsClient,
                            AsrClient asrClient,
                            Function<String, VxmlMedia> mediaFactory) {
        this.documentLoader = documentLoader != null ? documentLoader : new VxmlDocumentLoader();
        this.audioLoader = audioLoader != null ? audioLoader : new DefaultVxmlAudioLoader();
        this.ttsClient = ttsClient != null ? ttsClient : new DefaultTtsClient();
        this.asrClient = asrClient != null ? asrClient : new DefaultAsrClient();
        this.mediaFactory = mediaFactory;
    }

    public void setMediaFactory(Function<String, VxmlMedia> mediaFactory) {
        this.mediaFactory = mediaFactory;
    }

    public void setEventSink(Consumer<CcxmlEvent> eventSink) {
        this.eventSink = eventSink;
    }

    public int getPreparedDialogCount() {
        return preparedDialogs.size();
    }

    @Override
    public Mono<Void> prepareDialog(String dialogId, String src, String type) {
        return Mono.<Void>fromRunnable(() -> {
            try {
                VxmlDocument doc = loadDocument(src);
                String key = (dialogId != null && !dialogId.isBlank()) ? dialogId : src;
                if (key == null || key.isBlank()) {
                    throw new IllegalArgumentException("Either dialogId or src must be provided to prepareDialog");
                }
                cachePreparedDialog(key, doc);
                LOG.info("Prepared VoiceXML dialog: {}", key);
            } catch (Exception e) {
                LOG.error("Failed to prepare VoiceXML dialog: {}", src, e);
                throw new RuntimeException("Failed to prepare dialog: " + e.getMessage(), e);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<String> startDialog(String src, String type, String connectionId, String conferenceId, Map<String, Object> params) {
        return startDialog(null, src, type, connectionId, conferenceId, params);
    }

    @Override
    public Mono<String> startDialog(String preparedDialogId, String src, String type, String connectionId, String conferenceId, Map<String, Object> params) {
        return Mono.fromCallable(() -> {
            VxmlDocument doc = null;
            String dialogId = null;

            if (preparedDialogId != null && !preparedDialogId.isBlank()) {
                doc = preparedDialogs.remove(preparedDialogId);
                if (doc != null) {
                    dialogId = preparedDialogId;
                }
            }
            if (doc == null && src != null && !src.isBlank()) {
                doc = preparedDialogs.remove(src);
            }
            if (doc == null) {
                if (src == null || src.isBlank()) {
                    throw new IllegalArgumentException("No prepared dialog found for id '" + preparedDialogId + "' and no src provided");
                }
                doc = loadDocument(src);
            }
            if (dialogId == null) {
                dialogId = "vxml_dlg_" + UUID.randomUUID().toString().substring(0, 8);
            }

            final String activeDialogId = dialogId;
            Runnable onComplete = () -> {
                LOG.info("VoiceXML dialog {} completed", activeDialogId);
                VxmlSession finished = activeSessions.remove(activeDialogId);
                Consumer<CcxmlEvent> sink = eventSink;
                if (sink != null) {
                    Map<String, Object> exitParams = new HashMap<>();
                    if (finished != null) {
                        exitParams.putAll(finished.getSessionScope());
                        exitParams.putAll(finished.getDialogScope());
                    }
                    CcxmlEvent exitEvent = new CcxmlEvent("dialog.exit", connectionId, activeDialogId, conferenceId, exitParams);
                    sink.accept(exitEvent);
                }
            };

            String sessionKey = connectionId != null ? connectionId : activeDialogId;
            Function<String, VxmlMedia> mf = this.mediaFactory;
            VxmlMedia media = mf != null ? mf.apply(sessionKey) : null;

            VxmlSession vxmlSession = new VxmlSession(
                    sessionKey,
                    doc,
                    src != null ? src : activeDialogId,
                    documentLoader,
                    audioLoader,
                    ttsClient,
                    asrClient,
                    media,
                    onComplete
            );

            if (params != null) {
                for (Map.Entry<String, Object> entry : params.entrySet()) {
                    vxmlSession.setSessionVariable(entry.getKey(), entry.getValue());
                }
            }

            activeSessions.put(activeDialogId, vxmlSession);
            Schedulers.boundedElastic().schedule(() -> {
                try {
                    vxmlSession.start();
                } catch (Exception e) {
                    LOG.error("Error running VxmlSession {}", activeDialogId, e);
                    activeSessions.remove(activeDialogId, vxmlSession);
                    Consumer<CcxmlEvent> sink = eventSink;
                    if (sink != null) {
                        sink.accept(new CcxmlEvent("error.dialog", connectionId, activeDialogId, conferenceId,
                                Map.of("reason", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())));
                    }
                }
            });

            Consumer<CcxmlEvent> sink = eventSink;
            if (sink != null) {
                sink.accept(new CcxmlEvent("dialog.started", connectionId, activeDialogId, conferenceId, Collections.emptyMap()));
            }

            return activeDialogId;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private VxmlDocument loadDocument(String src) throws Exception {
        if (src == null || src.isBlank()) {
            throw new IllegalArgumentException("VoiceXML src cannot be null or blank");
        }
        if (src.trim().startsWith("<")) {
            return vxmlParser.parse(src);
        }
        return documentLoader.loadDocument(src);
    }

    private void cachePreparedDialog(String key, VxmlDocument doc) {
        boolean isNew = preparedDialogs.put(key, doc) == null;
        if (isNew) {
            preparedDialogOrder.offer(key);
            while (preparedDialogs.size() > MAX_PREPARED_DIALOGS) {
                String oldest = preparedDialogOrder.poll();
                if (oldest == null) break;
                preparedDialogs.remove(oldest);
            }
        }
    }

    @Override
    public Mono<Void> terminateDialog(String dialogId, boolean immediate) {
        return Mono.fromRunnable(() -> {
            VxmlSession session = activeSessions.remove(dialogId);
            if (session != null) {
                session.terminate();
            }
        });
    }

    public VxmlSession getActiveSession(String dialogId) {
        return activeSessions.get(dialogId);
    }
}
