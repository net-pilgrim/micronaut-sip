package net.pilgrim.sip.session;

import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.SipUri;
import net.pilgrim.sip.session.state.*;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Represents an active SIP session or dialog context governed by a Harel Statechart.
 */
public class SipSession {

    public enum State {
        INITIAL,
        EARLY,
        CONFIRMED,
        TERMINATED
    }

    private final String callId;
    private volatile String localTag;
    private volatile String remoteTag;
    private volatile InetSocketAddress remoteAddress;
    private volatile SipUri remoteTarget;
    private volatile List<String> routeSet = Collections.emptyList();

    // Harel Statechart Core State & Orthogonal Regions (atomic to prevent TERMINATED resurrection)
    private final AtomicReference<SipDialogState> dialogState = new AtomicReference<>(new InitialDialogState());
    private final SdpOfferAnswerContext offerAnswerContext = new SdpOfferAnswerContext();
    private final ReliableProvisionalContext reliableContext = new ReliableProvisionalContext();

    private final Instant createdAt = Instant.now();
    private volatile Instant lastAccessedAt = Instant.now();
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();

    public SipSession(String callId) {
        this.callId = callId;
    }

    public SipSession(String callId, InetSocketAddress remoteAddress) {
        this.callId = callId;
        this.remoteAddress = remoteAddress;
    }

    public String getCallId() {
        return callId;
    }

    public String getLocalTag() {
        return localTag;
    }

    public void setLocalTag(String localTag) {
        this.localTag = localTag;
    }

    public String getRemoteTag() {
        return remoteTag;
    }

    public void setRemoteTag(String remoteTag) {
        this.remoteTag = remoteTag;
    }

    public InetSocketAddress getRemoteAddress() {
        return remoteAddress;
    }

    public void setRemoteAddress(InetSocketAddress remoteAddress) {
        this.remoteAddress = remoteAddress;
    }

    public SipUri getRemoteTarget() {
        return remoteTarget;
    }

    public void setRemoteTarget(SipUri remoteTarget) {
        this.remoteTarget = remoteTarget;
    }

    public List<String> getRouteSet() {
        return routeSet;
    }

    public void setRouteSet(List<String> routeSet) {
        this.routeSet = routeSet != null ? List.copyOf(routeSet) : Collections.emptyList();
    }

    public State getState() {
        return dialogState.get().getId();
    }

    public SipDialogState getDialogState() {
        return dialogState.get();
    }

    public void transitionTo(SipDialogState newState) {
        if (newState == null) {
            return;
        }
        // RFC 3261 §12.3: Atomic transition prevents concurrent resurrection of a TERMINATED dialog
        dialogState.updateAndGet(cur -> (cur.isTerminal() && !newState.isTerminal()) ? cur : newState);
        touch();
    }

    public void setState(State state) {
        if (state == null) {
            return;
        }
        SipDialogState next = switch (state) {
            case INITIAL -> new InitialDialogState();
            case EARLY -> new EarlyDialogState();
            case CONFIRMED -> new ConfirmedDialogState();
            case TERMINATED -> new TerminatedDialogState();
        };
        transitionTo(next);
    }

    // ==========================================
    // Statechart Event Handlers
    // ==========================================

    public DialogTransitionResult handleInvite(SipRequest request, String sdpOffer) {
        touch();
        return dialogState.get().handleInvite(this, request, sdpOffer);
    }

    public DialogTransitionResult handleProvisional(SipResponse response) {
        touch();
        return dialogState.get().handleProvisional(this, response);
    }

    public DialogTransitionResult handleAck(SipRequest request, String sdpAnswer) {
        touch();
        return dialogState.get().handleAck(this, request, sdpAnswer);
    }

    public DialogTransitionResult handlePrack(SipRequest request, String rack, String prackBody) {
        touch();
        return dialogState.get().handlePrack(this, request, rack, prackBody);
    }

    public DialogTransitionResult handleBye(SipRequest request) {
        touch();
        return dialogState.get().handleBye(this, request);
    }

    public DialogTransitionResult handleCancel(SipRequest request) {
        touch();
        return dialogState.get().handleCancel(this, request);
    }

    public DialogTransitionResult handleTimeout(String reason) {
        touch();
        return dialogState.get().handleTimeout(this, reason);
    }

    public SdpOfferAnswerContext getOfferAnswerContext() {
        return offerAnswerContext;
    }

    public ReliableProvisionalContext getReliableContext() {
        return reliableContext;
    }

    public boolean isConfirmed() {
        return getState() == State.CONFIRMED;
    }

    public boolean isEarly() {
        return getState() == State.EARLY;
    }

    public boolean isTerminated() {
        return getState() == State.TERMINATED;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setAttribute(String key, Object value) {
        if (value == null) {
            attributes.remove(key);
            if ("rseq".equals(key)) {
                reliableContext.setRSeq(null);
            } else if ("cseqNumber".equals(key)) {
                reliableContext.setCSeqNumber(null);
            } else if ("cseqMethod".equals(key)) {
                reliableContext.setCSeqMethod(null);
            } else if ("prackSink".equals(key)) {
                reliableContext.setPrackSink(null);
            }
            return;
        }
        attributes.put(key, value);
        // Synchronize with typed orthogonal contexts
        if ("sdpOffer".equals(key) && value instanceof String sdp) {
            offerAnswerContext.setOffer(sdp);
        } else if ("sdpAnswer".equals(key) && value instanceof String sdp) {
            offerAnswerContext.setAnswer(sdp);
        } else if ("localSdpOffer".equals(key) && value instanceof String sdp) {
            offerAnswerContext.setLocalOffer(sdp);
        } else if ("awaitingAckSdpAnswer".equals(key) && Boolean.TRUE.equals(value)) {
            offerAnswerContext.setState(SdpOfferAnswerState.AWAITING_ACK_ANSWER);
        } else if ("rseq".equals(key) && value instanceof Long r) {
            reliableContext.setRSeq(r);
            if (reliableContext.getState() == net.pilgrim.sip.session.state.ReliableProvisionalState.NONE) {
                reliableContext.setState(net.pilgrim.sip.session.state.ReliableProvisionalState.AWAITING_PRACK);
            }
        } else if ("cseqNumber".equals(key) && value instanceof Long cseq) {
            reliableContext.setCSeqNumber(cseq);
        } else if ("cseqMethod".equals(key) && value instanceof String method) {
            reliableContext.setCSeqMethod(method);
        } else if ("prackSink".equals(key) && value instanceof reactor.core.publisher.Sinks.One sink) {
            reliableContext.setPrackSink((reactor.core.publisher.Sinks.One<Void>) sink);
            if (reliableContext.getState() == net.pilgrim.sip.session.state.ReliableProvisionalState.NONE) {
                reliableContext.setState(net.pilgrim.sip.session.state.ReliableProvisionalState.AWAITING_PRACK);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public <T> T getAttribute(String key) {
        if ("sdpOffer".equals(key)) {
            String offer = offerAnswerContext.getOffer();
            if (offer != null) return (T) offer;
        } else if ("sdpAnswer".equals(key)) {
            String answer = offerAnswerContext.getAnswer();
            if (answer != null) return (T) answer;
        } else if ("localSdpOffer".equals(key)) {
            String localOffer = offerAnswerContext.getLocalOffer();
            if (localOffer != null) return (T) localOffer;
        } else if ("awaitingAckSdpAnswer".equals(key)) {
            return (T) Boolean.valueOf(offerAnswerContext.isAwaitingAckAnswer());
        } else if ("rseq".equals(key)) {
            Long rseq = reliableContext.getRSeq();
            if (rseq != null) return (T) rseq;
        } else if ("cseqNumber".equals(key)) {
            Long cseq = reliableContext.getCSeqNumber();
            if (cseq != null) return (T) cseq;
        } else if ("cseqMethod".equals(key)) {
            String method = reliableContext.getCSeqMethod();
            if (method != null) return (T) method;
        } else if ("prackSink".equals(key)) {
            Object sink = reliableContext.getPrackSink();
            if (sink != null) return (T) sink;
        }
        return (T) attributes.get(key);
    }

    public Map<String, Object> getAttributes() {
        return attributes;
    }

    public Instant getLastAccessedAt() {
        return lastAccessedAt;
    }

    public void touch() {
        this.lastAccessedAt = Instant.now();
    }

    public boolean isExpired(Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            return false;
        }
        return Instant.now().isAfter(lastAccessedAt.plus(ttl));
    }
}
