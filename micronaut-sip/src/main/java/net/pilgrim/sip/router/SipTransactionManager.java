package net.pilgrim.sip.router;

import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.metrics.SipMetrics;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.session.SipSession;
import net.pilgrim.sip.session.SipSessionManager;
import net.pilgrim.sip.transport.SipMessageSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.Optional;
import java.util.UUID;

class SipTransactionManager {

    private static final Logger LOG = LoggerFactory.getLogger(SipTransactionManager.class);

    private final SipServerConfiguration configuration;
    private final SipSessionManager sessionManager;
    private final SipMetrics metrics;

    private final ConcurrentMap<String, PendingServerTransaction> pendingTransactions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Pending2xxRetransmission> pending2xxRetransmissions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, PendingReliableProvisional> pendingReliableResponses = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, SipResponse> nonInviteResponseCache = new ConcurrentHashMap<>();

    private volatile Scheduler timerScheduler = Schedulers.parallel();

    public SipTransactionManager(SipServerConfiguration configuration, SipSessionManager sessionManager, SipMetrics metrics) {
        this.configuration = configuration != null ? configuration : new SipServerConfiguration();
        this.sessionManager = sessionManager;
        this.metrics = metrics != null ? metrics : SipMetrics.NOOP;
    }

    public Scheduler getTimerScheduler() {
        return timerScheduler;
    }

    public void setTimerScheduler(Scheduler timerScheduler) {
        this.timerScheduler = timerScheduler != null ? timerScheduler : Schedulers.parallel();
    }

    public ConcurrentMap<String, PendingServerTransaction> getPendingTransactions() {
        return pendingTransactions;
    }

    public ConcurrentMap<String, Pending2xxRetransmission> getPending2xxRetransmissions() {
        return pending2xxRetransmissions;
    }

    public ConcurrentMap<String, PendingReliableProvisional> getPendingReliableResponses() {
        return pendingReliableResponses;
    }

    public ConcurrentMap<String, SipResponse> getNonInviteResponseCache() {
        return nonInviteResponseCache;
    }

    public int getPendingTransactionCount() {
        return pendingTransactions.size();
    }

    public int getPending2xxRetransmissionCount() {
        return pending2xxRetransmissions.size();
    }

    public boolean hasPending2xxRetransmission(String callId) {
        return pending2xxRetransmissions.containsKey(callId);
    }

    public int getPendingReliableProvisionalCount() {
        return pendingReliableResponses.size();
    }

    public boolean hasPendingReliableProvisional(String callId) {
        return pendingReliableResponses.containsKey(callId);
    }

    public int getNonInviteResponseCacheSize() {
        return nonInviteResponseCache.size();
    }

    public void cancelAllPendingTimers() {
        for (Pending2xxRetransmission p : pending2xxRetransmissions.values()) {
            p.cancel();
        }
        pending2xxRetransmissions.clear();
        for (PendingReliableProvisional p : pendingReliableResponses.values()) {
            p.cancel();
        }
        pendingReliableResponses.clear();
        nonInviteResponseCache.clear();
        pendingTransactions.clear();
    }

    public void startTimerGAndH(SipRequest request, SipResponse response, Consumer<SipResponse> sender) {
        String key = request.getCallId();
        Pending2xxRetransmission pending = new Pending2xxRetransmission(key, request, response, sender);
        pending2xxRetransmissions.put(key, pending);

        long t1 = configuration.getT1Ms();
        long t2 = configuration.getT2Ms();
        long timerH = configuration.getTimerHDelayMs();

        scheduleTimerG(pending, t1, t2);

        Disposable hDisp = Mono.delay(Duration.ofMillis(timerH), timerScheduler)
                .subscribe(tick -> {
                    if (pending.getAckReceived().compareAndSet(false, true)) {
                        LOG.warn("Timer H expired for Call-ID: {}. No ACK received within {}ms. Terminating session.", key, timerH);
                        pending2xxRetransmissions.remove(key);
                        Disposable retr = pending.getRetransmitDisposable().getAndSet(null);
                        if (retr != null) retr.dispose();

                        if (sessionManager != null) {
                            SipSession session = sessionManager.getSession(key);
                            if (session != null) {
                                session.setState(SipSession.State.TERMINATED);
                            }
                        }
                        metrics.requestRejected("timer_h_ack_timeout");

                        sendByeForUnackedInvite(pending);
                    }
                });
        pending.setTimerHDisposable(hDisp);
    }

    private void scheduleTimerG(Pending2xxRetransmission pending, long currentDelay, long t2) {
        Disposable d = Mono.delay(Duration.ofMillis(currentDelay), timerScheduler)
                .subscribe(tick -> {
                    if (pending.getAckReceived().get()) {
                        return;
                    }
                    LOG.debug("Timer G: Retransmitting 2xx OK for Call-ID: {} (interval: {}ms)", pending.getCallId(), currentDelay);
                    pending.getSender().accept(pending.getResponse());

                    long nextDelay = Math.min(currentDelay * 2, t2);
                    scheduleTimerG(pending, nextDelay, t2);
                });
        pending.setRetransmitDisposable(d);
    }

    private void sendByeForUnackedInvite(Pending2xxRetransmission pending) {
        Consumer<SipResponse> sender = pending.getSender();
        if (!(sender instanceof SipMessageSender msgSender)) {
            return;
        }
        SipRequest origReq = pending.getOriginalRequest();
        SipResponse resp = pending.getResponse();
        if (origReq == null || resp == null) {
            return;
        }

        try {
            SipUri targetUri = Optional.ofNullable(origReq.getContact())
                    .map(SipUri::extractUri)
                    .or(() -> Optional.ofNullable(origReq.getFrom()).map(SipUri::extractUri))
                    .orElseGet(origReq::getUri);

            SipRequest bye = new SipRequest(SipMethod.BYE, targetUri);
            bye.setRemoteAddress(origReq.getRemoteAddress());
            bye.setTransport(origReq.getTransport());

            bye.getHeaders().set(SipHeaders.TO, origReq.getFrom());
            String localTo = resp.getTo();
            if (localTo == null || localTo.isEmpty()) {
                localTo = origReq.getTo() + ";tag=" + UUID.randomUUID().toString().substring(0, 8);
            }
            bye.getHeaders().set(SipHeaders.FROM, localTo);
            bye.getHeaders().set(SipHeaders.CALL_ID, origReq.getCallId());
            bye.getHeaders().set(SipHeaders.CSEQ, "1 BYE");
            bye.getHeaders().set(SipHeaders.MAX_FORWARDS, "70");

            String host = "127.0.0.1";
            int port = 5060;
            if (origReq.getRemoteAddress() != null && origReq.getRemoteAddress().getAddress() != null) {
                host = origReq.getRemoteAddress().getAddress().getHostAddress();
            }
            String branch = "z9hG4bK-bye-" + UUID.randomUUID().toString().substring(0, 8);
            bye.getHeaders().set(SipHeaders.VIA, "SIP/2.0/UDP " + host + ":" + port + ";branch=" + branch + ";rport");

            LOG.info("Sending BYE for unacked INVITE Call-ID: {} to {}", origReq.getCallId(), targetUri);
            msgSender.sendRequest(bye);
        } catch (Exception e) {
            LOG.warn("Failed to send BYE for unacked INVITE Call-ID: {}: {}", origReq.getCallId(), e.getMessage());
        }
    }

    public void startReliableProvisionalRetransmission(SipRequest request, SipResponse response, long rseq, Consumer<SipResponse> sender) {
        String key = request.getCallId();
        PendingReliableProvisional pending = new PendingReliableProvisional(
                key, rseq, request.getCSeqNumber(), request.getMethod().name(), request, response, sender);
        pendingReliableResponses.put(key, pending);

        long t1 = configuration.getT1Ms();
        long t2 = configuration.getT2Ms();
        long timeoutDelay = configuration.getTimerBDelayMs();

        scheduleReliableProvisionalRetransmit(pending, t1, t2);

        Disposable timeoutDisp = Mono.delay(Duration.ofMillis(timeoutDelay), timerScheduler)
                .subscribe(tick -> {
                    if (pending.getPrackReceived().compareAndSet(false, true)) {
                        LOG.warn("PRACK timeout (64*T1) for Call-ID: {}. No PRACK received within {}ms.", key, timeoutDelay);
                        pendingReliableResponses.remove(key);
                        Disposable retr = pending.getRetransmitDisposable().getAndSet(null);
                        if (retr != null) retr.dispose();
                    }
                });
        pending.setTimeoutDisposable(timeoutDisp);
    }

    private void scheduleReliableProvisionalRetransmit(PendingReliableProvisional pending, long currentDelay, long t2) {
        Disposable d = Mono.delay(Duration.ofMillis(currentDelay), timerScheduler)
                .subscribe(tick -> {
                    if (pending.getPrackReceived().get()) {
                        return;
                    }
                    LOG.debug("Retransmitting reliable provisional response {} for Call-ID: {} (interval: {}ms)",
                            pending.getResponse().getStatusCode(), pending.getCallId(), currentDelay);
                    pending.getSender().accept(pending.getResponse());

                    long nextDelay = Math.min(currentDelay * 2, t2);
                    scheduleReliableProvisionalRetransmit(pending, nextDelay, t2);
                });
        pending.setRetransmitDisposable(d);
    }

    public static class PendingReliableProvisional {
        private final String callId;
        private final long rseq;
        private final long cseqNumber;
        private final String cseqMethod;
        private final SipRequest originalRequest;
        private final SipResponse response;
        private final Consumer<SipResponse> sender;
        private final AtomicBoolean prackReceived = new AtomicBoolean(false);
        private final AtomicReference<Disposable> retransmitDisposable = new AtomicReference<>();
        private final AtomicReference<Disposable> timeoutDisposable = new AtomicReference<>();

        public PendingReliableProvisional(String callId, long rseq, long cseqNumber, String cseqMethod,
                                           SipRequest originalRequest, SipResponse response, Consumer<SipResponse> sender) {
            this.callId = callId;
            this.rseq = rseq;
            this.cseqNumber = cseqNumber;
            this.cseqMethod = cseqMethod;
            this.originalRequest = originalRequest;
            this.response = response;
            this.sender = sender;
        }

        public String getCallId() { return callId; }
        public long getRSeq() { return rseq; }
        public long getCSeqNumber() { return cseqNumber; }
        public String getCSeqMethod() { return cseqMethod; }
        public SipRequest getOriginalRequest() { return originalRequest; }
        public SipResponse getResponse() { return response; }
        public Consumer<SipResponse> getSender() { return sender; }
        public AtomicBoolean getPrackReceived() { return prackReceived; }
        public AtomicReference<Disposable> getRetransmitDisposable() { return retransmitDisposable; }
        public void setRetransmitDisposable(Disposable d) { this.retransmitDisposable.set(d); }
        public void setTimeoutDisposable(Disposable d) { this.timeoutDisposable.set(d); }

        public void cancel() {
            prackReceived.set(true);
            Disposable d1 = retransmitDisposable.getAndSet(null);
            if (d1 != null) d1.dispose();
            Disposable d2 = timeoutDisposable.getAndSet(null);
            if (d2 != null) d2.dispose();
        }
    }

    public static class Pending2xxRetransmission {
        private final String callId;
        private final SipRequest originalRequest;
        private final SipResponse response;
        private final Consumer<SipResponse> sender;
        private final AtomicBoolean ackReceived = new AtomicBoolean(false);
        private final AtomicReference<Disposable> retransmitDisposable = new AtomicReference<>();
        private final AtomicReference<Disposable> timerHDisposable = new AtomicReference<>();

        public Pending2xxRetransmission(String callId, SipRequest originalRequest, SipResponse response, Consumer<SipResponse> sender) {
            this.callId = callId;
            this.originalRequest = originalRequest;
            this.response = response;
            this.sender = sender;
        }

        public Pending2xxRetransmission(String callId, SipResponse response, Consumer<SipResponse> sender) {
            this(callId, null, response, sender);
        }

        public String getCallId() {
            return callId;
        }

        public SipRequest getOriginalRequest() {
            return originalRequest;
        }

        public SipResponse getResponse() {
            return response;
        }

        public Consumer<SipResponse> getSender() {
            return sender;
        }

        public AtomicBoolean getAckReceived() {
            return ackReceived;
        }

        public AtomicReference<Disposable> getRetransmitDisposable() {
            return retransmitDisposable;
        }

        public void setRetransmitDisposable(Disposable d) {
            this.retransmitDisposable.set(d);
        }

        public void setTimerHDisposable(Disposable d) {
            this.timerHDisposable.set(d);
        }

        public void cancel() {
            ackReceived.set(true);
            Disposable d1 = retransmitDisposable.getAndSet(null);
            if (d1 != null) d1.dispose();
            Disposable d2 = timerHDisposable.getAndSet(null);
            if (d2 != null) d2.dispose();
        }
    }
}
