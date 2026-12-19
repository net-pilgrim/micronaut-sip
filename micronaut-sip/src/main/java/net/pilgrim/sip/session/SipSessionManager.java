package net.pilgrim.sip.session;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipMessage;
import net.pilgrim.sip.model.SipRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages active SIP dialog sessions with TTL eviction and capacity capping.
 */
@Singleton
public class SipSessionManager {

    private static final Logger LOG = LoggerFactory.getLogger(SipSessionManager.class);

    private final Map<String, SipSession> sessions = new ConcurrentHashMap<>();
    private final Duration sessionTtl;
    private final int maxSessions;

    public SipSessionManager() {
        this(Duration.ofMinutes(30), 10000);
    }

    @Inject
    public SipSessionManager(SipServerConfiguration config) {
        this(
                Duration.ofMillis(config != null ? config.getSessionTtlMs() : 1800000),
                config != null ? config.getMaxSessions() : 10000
        );
    }

    public SipSessionManager(Duration sessionTtl, int maxSessions) {
        this.sessionTtl = sessionTtl != null ? sessionTtl : Duration.ofMinutes(30);
        this.maxSessions = maxSessions > 0 ? maxSessions : 10000;
    }

    public SipSession getOrCreateSession(String callId, InetSocketAddress remoteAddress) {
        return getOrCreateDialog(callId, null, null, remoteAddress);
    }

    /**
     * Gets or creates a dialog session keyed by RFC 3261 §12 dialog ID (Call-ID + local tag + remote tag)
     * when tags are present, preventing forked dialogs sharing a Call-ID from colliding.
     */
    public SipSession getOrCreateDialog(String callId, String localTag, String remoteTag, InetSocketAddress remoteAddress) {
        if (callId == null) {
            return new SipSession("anonymous-" + System.nanoTime(), remoteAddress);
        }

        String key = dialogKey(callId, localTag, remoteTag);
        SipSession existing = sessions.get(key);
        if (existing != null) {
            if (existing.isExpired(sessionTtl)) {
                LOG.debug("Session for {} expired, creating fresh session.", key);
                sessions.remove(key, existing);
            } else {
                existing.touch();
                return existing;
            }
        }

        if (sessions.size() >= maxSessions) {
            evictExpiredSessions();
            if (sessions.size() >= maxSessions) {
                evictOldestSession();
            }
        }

        return sessions.compute(key, (k, current) -> {
            if (current != null && !current.isExpired(sessionTtl)) {
                current.touch();
                return current;
            }
            SipSession created = new SipSession(callId, remoteAddress);
            if (localTag != null && !localTag.isBlank()) created.setLocalTag(localTag);
            if (remoteTag != null && !remoteTag.isBlank()) created.setRemoteTag(remoteTag);
            return created;
        });
    }

    public SipSession getOrCreateSession(SipRequest request) {
        if (request == null) return null;
        String callId = request.getCallId();
        String toTag = extractTag(request.getTo());
        String fromTag = extractTag(request.getFrom());
        if (toTag != null && fromTag != null) {
            // In-dialog request: prefer exact dialog key if tracked, else fallback to pre-tag Call-ID session
            Optional<SipSession> exact = findDialog(callId, toTag, fromTag);
            if (exact.isPresent()) return exact.get();
            Optional<SipSession> byCallId = findSession(callId);
            if (byCallId.isPresent()) {
                SipSession s = byCallId.get();
                if (s.getLocalTag() == null || s.getLocalTag().equals(toTag)) {
                    return s;
                }
            }
            return getOrCreateDialog(callId, toTag, fromTag, request.getRemoteAddress());
        }
        return getOrCreateSession(callId, request.getRemoteAddress());
    }

    public Optional<SipSession> findDialog(String callId, String localTag, String remoteTag) {
        if (callId == null) return Optional.empty();
        return findByKey(dialogKey(callId, localTag, remoteTag));
    }

    public Optional<SipSession> findSession(SipMessage message) {
        if (message == null || message.getCallId() == null) return Optional.empty();
        String toTag = extractTag(message.getTo());
        String fromTag = extractTag(message.getFrom());
        if (toTag != null && fromTag != null) {
            Optional<SipSession> byDialog = findDialog(message.getCallId(), toTag, fromTag);
            if (byDialog.isPresent()) return byDialog;
        }
        return findSession(message.getCallId());
    }

    public Optional<SipSession> findSession(String callId) {
        if (callId == null) return Optional.empty();
        return findByKey(callId);
    }

    private Optional<SipSession> findByKey(String key) {
        SipSession session = sessions.get(key);
        if (session == null) return Optional.empty();

        if (session.isExpired(sessionTtl)) {
            sessions.remove(key, session);
            return Optional.empty();
        }

        session.touch();
        return Optional.of(session);
    }

    public SipSession getSession(String callId) {
        return findSession(callId).orElse(null);
    }

    public void removeSession(String callId) {
        if (callId != null) {
            sessions.remove(callId);
        }
    }

    public void removeDialog(String callId, String localTag, String remoteTag) {
        if (callId != null) {
            sessions.remove(dialogKey(callId, localTag, remoteTag));
        }
    }

    public static String dialogKey(String callId, String localTag, String remoteTag) {
        if (localTag != null && !localTag.isBlank() && remoteTag != null && !remoteTag.isBlank()) {
            return callId + "|" + localTag.trim() + "|" + remoteTag.trim();
        }
        return callId;
    }

    public static String extractTag(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) return null;
        String lower = headerValue.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf("tag=");
        if (idx == -1) return null;
        int start = idx + 4;
        int end = headerValue.indexOf(';', start);
        String tag = (end != -1 ? headerValue.substring(start, end) : headerValue.substring(start)).trim();
        return tag.isEmpty() ? null : tag;
    }

    public int getActiveSessionCount() {
        return sessions.size();
    }

    public Duration getSessionTtl() {
        return sessionTtl;
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    /**
     * Evicts any sessions that have expired or reached TERMINATED state.
     * @return the number of evicted sessions
     */
    public int evictExpiredSessions() {
        int evicted = 0;
        Iterator<Map.Entry<String, SipSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, SipSession> entry = it.next();
            SipSession session = entry.getValue();
            if (session.getState() == SipSession.State.TERMINATED || session.isExpired(sessionTtl)) {
                it.remove();
                evicted++;
            }
        }
        if (evicted > 0) {
            LOG.debug("Evicted {} expired or terminated SIP session(s). Active sessions: {}", evicted, sessions.size());
        }
        return evicted;
    }

    private void evictOldestSession() {
        String oldestCallId = null;
        Instant oldestTime = Instant.MAX;

        for (Map.Entry<String, SipSession> entry : sessions.entrySet()) {
            Instant accessed = entry.getValue().getLastAccessedAt();
            if (accessed.isBefore(oldestTime)) {
                oldestTime = accessed;
                oldestCallId = entry.getKey();
            }
        }

        if (oldestCallId != null) {
            sessions.remove(oldestCallId);
            LOG.warn("Reached maximum SIP session capacity ({}); evicted oldest session for Call-ID {}", maxSessions, oldestCallId);
        }
    }
}
