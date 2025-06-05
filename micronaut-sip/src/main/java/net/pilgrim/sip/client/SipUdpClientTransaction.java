package net.pilgrim.sip.client;

import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.model.SipTransport;
import net.pilgrim.sip.transport.SipNettyServer;
import net.pilgrim.sip.transport.SipResponseRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Executes RFC 3261 §17.1 UDP client transactions (Timers A, B, D, E, F, and ring timeout)
 * and routes provisional/final responses from {@link SipResponseRouter}.
 */
final class SipUdpClientTransaction {

    private static final Logger LOG = LoggerFactory.getLogger(SipUdpClientTransaction.class);

    private final SipNettyServer server;
    private final SipResponseRouter responseRouter;
    private final SipServerConfiguration configuration;
    private final SipClientRequestFactory requestFactory;

    SipUdpClientTransaction(SipNettyServer server,
                            SipResponseRouter responseRouter,
                            SipServerConfiguration configuration,
                            SipClientRequestFactory requestFactory) {
        this.server = server;
        this.responseRouter = responseRouter;
        this.configuration = configuration;
        this.requestFactory = requestFactory;
    }

    Flux<SipResponse> sendWithProvisional(SipRequest request,
                                          InetSocketAddress destination,
                                          boolean autoPrepareHeaders,
                                          Duration timeout) {
        boolean isInvite = request.getMethod() == SipMethod.INVITE;
        long initialTimeoutMs = (timeout != null)
                ? timeout.toMillis()
                : (isInvite ? configuration.getTimerBDelayMs() : configuration.getTimerFDelayMs());

        return Flux.create(sink -> {
            AtomicBoolean disposed = new AtomicBoolean(false);
            AtomicReference<String> txKeyRef = new AtomicReference<>();
            AtomicReference<String> methodKeyRef = new AtomicReference<>();

            Runnable unregisterListeners = () -> {
                if (disposed.compareAndSet(false, true)) {
                    String k = txKeyRef.get();
                    if (k != null) responseRouter.unregisterListener(k);
                    String m = methodKeyRef.get();
                    if (m != null) responseRouter.unregisterListener(m);
                }
            };

            try {
                if (autoPrepareHeaders) {
                    requestFactory.prepareHeaders(request, SipTransport.UDP);
                } else {
                    requestFactory.ensureVia(request, SipTransport.UDP, server.getUdpPort());
                }

                String branch = SipClientRequestFactory.extractBranch(request);
                String methodKey = (branch != null) ? (branch + ":" + request.getMethod().name()) : null;
                String transactionKey = branch != null ? branch : request.getCallId();
                txKeyRef.set(transactionKey);
                methodKeyRef.set(methodKey);

                AtomicBoolean inviteProvisionalReceived = new AtomicBoolean(false);
                AtomicBoolean nonInviteProceeding = new AtomicBoolean(false);
                AtomicBoolean finalResponseReceived = new AtomicBoolean(false);
                AtomicBoolean ringTimeoutStarted = new AtomicBoolean(false);
                AtomicBoolean timerDActive = new AtomicBoolean(false);
                AtomicReference<Disposable> retransmitTimer = new AtomicReference<>();
                AtomicReference<Disposable> timeoutTimer = new AtomicReference<>();

                Consumer<String> scheduleTimeout = timerName -> {
                    long delayMs = "Ring timeout".equals(timerName) ? configuration.getRingTimeoutMs() : initialTimeoutMs;
                    Disposable d = Mono.delay(Duration.ofMillis(delayMs), Schedulers.parallel())
                            .subscribe(tick -> {
                                if (!sink.isCancelled() && !finalResponseReceived.get()) {
                                    unregisterListeners.run();
                                    sink.error(new TimeoutException(timerName + " expired after " + delayMs + "ms without response"));
                                }
                            });
                    Disposable old = timeoutTimer.getAndSet(d);
                    if (old != null) old.dispose();
                };

                scheduleTimeout.accept(isInvite ? "Timer B" : "Timer F");

                if (configuration.isClientRetransmitEnabled()) {
                    scheduleRetransmissions(request, destination, configuration.getT1Ms(), configuration.getT2Ms(),
                            isInvite, inviteProvisionalReceived, nonInviteProceeding, finalResponseReceived, sink, retransmitTimer);
                }

                Consumer<SipResponse> listener = response -> {
                    if (finalResponseReceived.get()) {
                        if (isInvite && response.getStatusCode() >= 300) {
                            LOG.debug("Timer D: Absorbing retransmitted {} response and resending ACK for Call-ID: {}",
                                    response.getStatusCode(), request.getCallId());
                            server.sendUdp(requestFactory.buildAck(request, response, SipTransport.UDP), destination);
                        }
                        return;
                    }

                    if (response.isProvisional()) {
                        if (isInvite) {
                            inviteProvisionalReceived.set(true);
                            Disposable retr = retransmitTimer.getAndSet(null);
                            if (retr != null) retr.dispose();
                            Disposable currentTimeout = timeoutTimer.getAndSet(null);
                            if (currentTimeout != null) currentTimeout.dispose();
                            if (configuration.getRingTimeoutMs() > 0 && ringTimeoutStarted.compareAndSet(false, true)) {
                                scheduleTimeout.accept("Ring timeout");
                            }
                        } else if (nonInviteProceeding.compareAndSet(false, true) && configuration.isClientRetransmitEnabled()) {
                            // RFC 3261 §17.1.2.2: Non-INVITE Proceeding continues Timer E at interval T2
                            Disposable retr = retransmitTimer.getAndSet(null);
                            if (retr != null) retr.dispose();
                            long t2 = configuration.getT2Ms();
                            scheduleRetransmissions(request, destination, t2, t2, false,
                                    inviteProvisionalReceived, nonInviteProceeding, finalResponseReceived, sink, retransmitTimer);
                        }
                        sink.next(response);
                    } else if (response.isFinal()) {
                        finalResponseReceived.set(true);
                        Disposable retr = retransmitTimer.getAndSet(null);
                        if (retr != null) retr.dispose();
                        Disposable currentTimeout = timeoutTimer.getAndSet(null);
                        if (currentTimeout != null) currentTimeout.dispose();

                        if (isInvite && response.getStatusCode() >= 300) {
                            timerDActive.set(true);
                            server.sendUdp(requestFactory.buildAck(request, response, SipTransport.UDP), destination);
                            long timerDMs = configuration.getTimerDDelayMs();
                            if (timerDMs > 0) {
                                Mono.delay(Duration.ofMillis(timerDMs), Schedulers.parallel())
                                        .subscribe(t -> unregisterListeners.run());
                            } else {
                                unregisterListeners.run();
                            }
                        }

                        sink.next(response);
                        sink.complete();
                    }
                };

                responseRouter.registerListener(transactionKey, listener);
                if (methodKey != null) {
                    responseRouter.registerListener(methodKey, listener);
                }

                sink.onDispose(() -> {
                    Disposable t = timeoutTimer.getAndSet(null);
                    if (t != null) t.dispose();
                    Disposable r = retransmitTimer.getAndSet(null);
                    if (r != null) r.dispose();
                    if (!timerDActive.get()) {
                        unregisterListeners.run();
                    }
                });

                server.sendUdp(request, destination);
            } catch (Exception e) {
                unregisterListeners.run();
                sink.error(e);
            }
        });
    }

    private void scheduleRetransmissions(SipRequest request,
                                         InetSocketAddress destination,
                                         long currentDelay,
                                         long t2,
                                         boolean isInvite,
                                         AtomicBoolean inviteProvisionalReceived,
                                         AtomicBoolean nonInviteProceeding,
                                         AtomicBoolean finalResponseReceived,
                                         FluxSink<SipResponse> sink,
                                         AtomicReference<Disposable> retransmitTimer) {
        Disposable d = Mono.delay(Duration.ofMillis(currentDelay), Schedulers.parallel())
                .subscribe(tick -> {
                    if (finalResponseReceived.get() || sink.isCancelled() || (isInvite && inviteProvisionalReceived.get())) {
                        return;
                    }
                    LOG.debug("Retransmitting SIP {} Call-ID: {} (interval: {}ms)",
                            request.getMethod(), request.getCallId(), currentDelay);
                    server.sendUdp(request, destination);

                    long nextDelay = isInvite
                            ? (currentDelay * 2)
                            : (nonInviteProceeding.get() ? t2 : Math.min(currentDelay * 2, t2));
                    scheduleRetransmissions(request, destination, nextDelay, t2, isInvite,
                            inviteProvisionalReceived, nonInviteProceeding, finalResponseReceived, sink, retransmitTimer);
                });
        Disposable prev = retransmitTimer.getAndSet(d);
        if (prev != null && prev != d) {
            prev.dispose();
        }
    }
}
