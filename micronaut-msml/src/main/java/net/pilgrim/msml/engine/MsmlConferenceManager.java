package net.pilgrim.msml.engine;

import jakarta.inject.Singleton;
import net.pilgrim.msml.model.AudioMixConfig;
import net.pilgrim.msml.model.MsmlCommand;
import net.pilgrim.msml.model.StreamDirection;
import net.pilgrim.msml.model.result.MsmlEvent;
import net.pilgrim.msml.model.result.MsmlResult;
import net.pilgrim.sip.rtp.media.AudioFrame;
import net.pilgrim.sip.rtp.media.AudioProcessor;
import net.pilgrim.sip.rtp.media.RtpMediaSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Manages RFC 5707 multi-party conference bridges with 20ms frame-aligned PCM-16LE audio mixing
 * across RTP media streams.
 */
@Singleton
public class MsmlConferenceManager {

    private static final Logger LOG = LoggerFactory.getLogger(MsmlConferenceManager.class);
    private static final int MAX_QUEUED_FRAMES_PER_PARTICIPANT = 5;

    private static final ScheduledExecutorService MIXER_SCHEDULER = Executors.newScheduledThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors() / 2),
            r -> {
                Thread t = new Thread(r, "msml-conf-mixer");
                t.setDaemon(true);
                return t;
            }
    );

    private final Map<String, ConferenceBridge> conferences = new ConcurrentHashMap<>();
    private final List<Consumer<MsmlEvent>> eventListeners = new CopyOnWriteArrayList<>();

    public void addEventListener(Consumer<MsmlEvent> listener) {
        if (listener != null) {
            eventListeners.add(listener);
        }
    }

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
                LOG.warn("Error notifying conference event: {}", event.name(), t);
            }
        }
    }

    public MsmlResult createConference(MsmlCommand.CreateConference cmd) {
        String confId = cmd.target().id();
        if (conferences.containsKey(confId)) {
            LOG.warn("Conference {} already exists", confId);
            return MsmlResult.error(confId, 400, "Conference already exists: " + confId);
        }

        ConferenceBridge bridge = new ConferenceBridge(confId, cmd.audioMix(), cmd.deleteWhen(), this::onParticipantLeft);
        conferences.put(confId, bridge);
        LOG.info("Created MSML conference bridge: {}", confId);
        return MsmlResult.ok(confId);
    }

    public MsmlResult modifyConference(MsmlCommand.ModifyConference cmd) {
        String confId = cmd.target().id();
        ConferenceBridge bridge = conferences.get(confId);
        if (bridge == null) {
            return MsmlResult.error(confId, 404, "Conference not found: " + confId);
        }
        bridge.updateMixConfig(cmd.audioMix());
        LOG.info("Modified MSML conference bridge: {}", confId);
        return MsmlResult.ok(confId);
    }

    public MsmlResult destroyConference(MsmlCommand.DestroyConference cmd) {
        String confId = cmd.target().id();
        ConferenceBridge bridge = conferences.remove(confId);
        if (bridge == null) {
            return MsmlResult.error(confId, 404, "Conference not found: " + confId);
        }
        bridge.close();
        LOG.info("Destroyed MSML conference bridge: {}", confId);
        return MsmlResult.ok(confId);
    }

    public MsmlResult join(MsmlCommand.Join cmd, RtpMediaSession session) {
        // One ID is conference, the other is connection
        String confId = resolveConferenceId(cmd.id1().toString(), cmd.id2().toString());
        String callId = resolveConnectionId(cmd.id1().toString(), cmd.id2().toString());

        if (confId == null) {
            return MsmlResult.error(400, "Join target missing conference id (conf:...)");
        }
        if (session == null) {
            return MsmlResult.error(404, "Connection session not found for Call-ID: " + callId);
        }

        ConferenceBridge bridge = conferences.get(confId);
        if (bridge == null) {
            return MsmlResult.error(confId, 404, "Conference bridge not found: " + confId);
        }

        bridge.addParticipant(callId, session, cmd.direction());
        LOG.info("Joined Call-ID {} to conference {} with direction {}", callId, confId, cmd.direction());
        return MsmlResult.ok();
    }

    public MsmlResult unjoin(MsmlCommand.Unjoin cmd, RtpMediaSession session) {
        String confId = resolveConferenceId(cmd.id1().toString(), cmd.id2().toString());
        String callId = resolveConnectionId(cmd.id1().toString(), cmd.id2().toString());

        if (confId == null) {
            return MsmlResult.error(400, "Unjoin target missing conference id (conf:...)");
        }

        ConferenceBridge bridge = conferences.get(confId);
        if (bridge == null) {
            return MsmlResult.error(confId, 404, "Conference bridge not found: " + confId);
        }

        bridge.removeParticipant(callId);
        LOG.info("Unjoined Call-ID {} from conference {}", callId, confId);
        return MsmlResult.ok();
    }

    /**
     * Removes a disconnected connection from every conference it is joined to (used on SIP BYE).
     */
    public void removeParticipantFromAllConferences(String callId) {
        if (callId == null || callId.isBlank()) {
            return;
        }
        for (ConferenceBridge bridge : List.copyOf(conferences.values())) {
            bridge.removeParticipant(callId);
        }
    }

    public boolean hasConference(String confId) {
        return conferences.containsKey(confId);
    }

    public Optional<ConferenceBridge> getConference(String confId) {
        return Optional.ofNullable(conferences.get(confId));
    }

    private void onParticipantLeft(ConferenceBridge bridge) {
        if ("nomedia".equalsIgnoreCase(bridge.deleteWhen()) && bridge.getParticipantCount() == 0) {
            LOG.info("Conference {} has no media remaining, triggering nomedia and cleanup", bridge.confId());
            conferences.remove(bridge.confId());
            bridge.close();
            notifyEvent(MsmlEvent.of(MsmlEvent.CONF_NOMEDIA, bridge.confId()));
        }
    }

    private static String resolveConferenceId(String id1, String id2) {
        if (id1.startsWith("conf:")) return id1.substring(5);
        if (id2.startsWith("conf:")) return id2.substring(5);
        return null;
    }

    private static String resolveConnectionId(String id1, String id2) {
        if (id1.startsWith("conn:")) return id1.substring(5);
        if (id2.startsWith("conn:")) return id2.substring(5);
        return id1.startsWith("conf:") ? id2 : id1;
    }

    // =========================================================================
    // Conference Bridge Inner Class
    // =========================================================================

    public static final class ConferenceBridge implements AutoCloseable {
        private final String confId;
        private volatile AudioMixConfig mixConfig;
        private final String deleteWhen;
        private final Consumer<ConferenceBridge> onEmptyCallback;
        private final Map<String, Participant> participants = new ConcurrentHashMap<>();
        private ScheduledFuture<?> mixerFuture;
        private volatile boolean closed = false;

        public ConferenceBridge(String confId, AudioMixConfig mixConfig, String deleteWhen, Consumer<ConferenceBridge> onEmptyCallback) {
            this.confId = confId;
            this.mixConfig = mixConfig != null ? mixConfig : AudioMixConfig.standardPcm();
            this.deleteWhen = deleteWhen != null ? deleteWhen : "nomedia";
            this.onEmptyCallback = onEmptyCallback;
        }

        public String confId() {
            return confId;
        }

        public AudioMixConfig mixConfig() {
            return mixConfig;
        }

        public String deleteWhen() {
            return deleteWhen;
        }

        public void updateMixConfig(AudioMixConfig config) {
            if (config != null) {
                this.mixConfig = config;
            }
        }

        public int getParticipantCount() {
            return participants.size();
        }

        public synchronized void addParticipant(String callId, RtpMediaSession session, StreamDirection direction) {
            if (closed) {
                return;
            }
            // Replace in-place without invoking onEmptyCallback so re-joining a lone participant (e.g. to mute) does not destroy the conference
            Participant previous = participants.remove(callId);
            if (previous != null) {
                previous.session().removeAudioProcessor(previous.processor());
            }

            ArrayBlockingQueue<byte[]> inboundQueue = new ArrayBlockingQueue<>(MAX_QUEUED_FRAMES_PER_PARTICIPANT);
            AudioProcessor processor = frame -> enqueueFrame(inboundQueue, frame);
            Participant participant = new Participant(callId, session, direction, processor, inboundQueue);
            if (participant.canSend()) {
                session.addInboundProcessor(processor);
            }

            participants.put(callId, participant);
            ensureMixerStarted();
        }

        public synchronized void removeParticipant(String callId) {
            Participant removed = participants.remove(callId);
            if (removed != null) {
                removed.session().removeAudioProcessor(removed.processor());
                removed.inboundFrames().clear();
                if (participants.isEmpty()) {
                    stopMixer();
                }
                if (onEmptyCallback != null) {
                    onEmptyCallback.accept(this);
                }
            }
        }

        private void ensureMixerStarted() {
            if (mixerFuture == null && !closed) {
                mixerFuture = MIXER_SCHEDULER.scheduleAtFixedRate(this::mixTick, 20, 20, TimeUnit.MILLISECONDS);
            }
        }

        private void stopMixer() {
            if (mixerFuture != null) {
                mixerFuture.cancel(false);
                mixerFuture = null;
            }
        }

        private static void enqueueFrame(ArrayBlockingQueue<byte[]> queue, AudioFrame frame) {
            byte[] pcm = frame != null ? frame.getPcm16Le() : null;
            if (pcm == null || pcm.length == 0) {
                return;
            }
            byte[] copy = Arrays.copyOf(pcm, pcm.length);
            if (!queue.offer(copy)) {
                queue.poll(); // drop oldest frame to keep latency bounded
                queue.offer(copy);
            }
        }

        /**
         * 20ms frame-aligned PCM-16LE mixer: sums all active speakers per receiver (excluding self-echo),
         * applies configured gain, clamps to 16-bit signed PCM, and emits at most one frame per 20ms tick.
         */
        void mixTick() {
            if (closed || participants.isEmpty()) {
                return;
            }

            Map<String, byte[]> tickFrames = new LinkedHashMap<>();
            int maxLen = 0;
            for (Participant p : participants.values()) {
                if (p.canSend()) {
                    byte[] frame = p.inboundFrames().poll();
                    if (frame != null && frame.length >= 2) {
                        tickFrames.put(p.callId(), frame);
                        if (frame.length > maxLen) {
                            maxLen = frame.length;
                        }
                    }
                }
            }
            if (tickFrames.isEmpty()) {
                return;
            }

            int expectedFrameBytes = resolveFrameBytes(mixConfig);
            int frameBytes = Math.min(Math.max(maxLen, expectedFrameBytes), expectedFrameBytes * 2);
            frameBytes = (frameBytes / 2) * 2;
            double gainLinear = resolveGainLinear(mixConfig);

            for (Participant receiver : participants.values()) {
                if (!receiver.canReceive() || receiver.session().isClosed()) {
                    continue;
                }
                int contributors = 0;
                int sampleCount = frameBytes / 2;
                int[] accum = new int[sampleCount];

                for (Map.Entry<String, byte[]> entry : tickFrames.entrySet()) {
                    if (entry.getKey().equals(receiver.callId())) {
                        continue; // exclude receiver's own audio (no self-echo)
                    }
                    byte[] src = entry.getValue();
                    int samples = Math.min(sampleCount, src.length / 2);
                    for (int i = 0; i < samples; i++) {
                        short s = (short) ((src[i * 2] & 0xFF) | (src[i * 2 + 1] << 8));
                        accum[i] += s;
                    }
                    contributors++;
                }

                if (contributors == 0) {
                    continue;
                }

                byte[] mixed = new byte[frameBytes];
                for (int i = 0; i < sampleCount; i++) {
                    int scaled = (int) Math.round(accum[i] * gainLinear);
                    short clamped = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, scaled));
                    mixed[i * 2] = (byte) (clamped & 0xFF);
                    mixed[i * 2 + 1] = (byte) ((clamped >> 8) & 0xFF);
                }

                try {
                    receiver.session().sendAudioFrame(mixed, false).subscribe();
                } catch (Throwable t) {
                    LOG.warn("Failed sending mixed audio frame to participant {}: {}", receiver.callId(), t.getMessage());
                }
            }
        }

        private static int resolveFrameBytes(AudioMixConfig cfg) {
            int sampleRate = 8000;
            if (cfg != null && cfg.sampleRate() != null) {
                try {
                    sampleRate = Math.max(8000, Math.min(48000, Integer.parseInt(cfg.sampleRate().trim())));
                } catch (NumberFormatException ignored) {}
            }
            int channels = (cfg != null && cfg.channels() > 0) ? Math.min(2, cfg.channels()) : 1;
            return (sampleRate / 50) * 2 * channels;
        }

        private static double resolveGainLinear(AudioMixConfig cfg) {
            if (cfg == null || cfg.gain() == null || cfg.gain().isBlank() || "0".equals(cfg.gain().trim())) {
                return 1.0;
            }
            try {
                String raw = cfg.gain().trim().toLowerCase(Locale.ROOT).replace("db", "").trim();
                double db = Math.max(-40.0, Math.min(20.0, Double.parseDouble(raw)));
                return Math.pow(10.0, db / 20.0);
            } catch (NumberFormatException ignored) {
                return 1.0;
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            stopMixer();
            for (Participant participant : participants.values()) {
                participant.session().removeAudioProcessor(participant.processor());
                participant.inboundFrames().clear();
            }
            participants.clear();
        }
    }

    public record Participant(
            String callId,
            RtpMediaSession session,
            StreamDirection direction,
            AudioProcessor processor,
            ArrayBlockingQueue<byte[]> inboundFrames
    ) {
        public boolean canSend() {
            return direction == StreamDirection.SENDRECV || direction == StreamDirection.SENDONLY;
        }

        public boolean canReceive() {
            return direction == StreamDirection.SENDRECV || direction == StreamDirection.RECVONLY;
        }
    }
}
