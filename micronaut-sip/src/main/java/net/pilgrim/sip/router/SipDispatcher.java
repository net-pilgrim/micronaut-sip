package net.pilgrim.sip.router;

import io.micronaut.context.BeanContext;
import io.micronaut.context.processor.ExecutableMethodProcessor;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.ExecutableMethod;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sip.annotation.SipController;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.filter.SipFilterChain;
import net.pilgrim.sip.filter.SipServerFilter;
import net.pilgrim.sip.metrics.SipMetrics;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.session.SipSession;
import net.pilgrim.sip.session.SipSessionManager;
import net.pilgrim.sip.transport.SipMessageSender;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Dispatches incoming SIP requests to annotated {@link SipController} handlers reactively.
 * <p>
 * Coordinates {@link SipRouteRegistry} (route and {@code @SipError} discovery/matching),
 * {@link SipFilterPipeline} ({@code @SipFilter} chain execution),
 * {@link SipRequestValidator} (RFC 3261/3262 header &amp; extension checks), and
 * {@link SipTransactionManager} (pending INVITE tracking, CANCEL/487, Timer G/H/J, 100 Trying, 100rel/PRACK).
 */
@Singleton
public class SipDispatcher implements ExecutableMethodProcessor<SipController> {

    private static final Logger LOG = LoggerFactory.getLogger(SipDispatcher.class);

    private final SipSessionManager sessionManager;
    private final SipServerConfiguration configuration;
    private final SipMetrics metrics;
    private final SipRouteRegistry routeRegistry;
    private final SipFilterPipeline filterPipeline;
    private final SipRequestValidator validator;
    private final SipTransactionManager transactionManager;

    public SipDispatcher(BeanContext beanContext, SipSessionManager sessionManager) {
        this(beanContext, sessionManager, new SipServerConfiguration(), null, null);
    }

    public SipDispatcher(BeanContext beanContext, SipSessionManager sessionManager, SipServerConfiguration configuration) {
        this(beanContext, sessionManager, configuration, null, null);
    }

    public SipDispatcher(BeanContext beanContext, SipSessionManager sessionManager, SipServerConfiguration configuration, @Nullable SipMetrics metrics) {
        this(beanContext, sessionManager, configuration, metrics, null);
    }

    @Inject
    public SipDispatcher(BeanContext beanContext,
                         SipSessionManager sessionManager,
                         SipServerConfiguration configuration,
                         @Nullable SipMetrics metrics,
                         @Nullable List<SipServerFilter> filters) {
        this.sessionManager = sessionManager;
        this.configuration = configuration != null ? configuration : new SipServerConfiguration();
        this.metrics = metrics != null ? metrics : SipMetrics.NOOP;
        this.routeRegistry = new SipRouteRegistry(beanContext);
        this.filterPipeline = new SipFilterPipeline(beanContext, filters);
        this.validator = new SipRequestValidator(this.metrics);
        this.transactionManager = new SipTransactionManager(this.configuration, this.sessionManager, this.metrics);
    }

    public Scheduler getTimerScheduler() {
        return transactionManager.getTimerScheduler();
    }

    public void setTimerScheduler(Scheduler timerScheduler) {
        transactionManager.setTimerScheduler(timerScheduler);
    }

    public void addFilter(SipServerFilter filter) {
        filterPipeline.addFilter(filter);
    }

    public void removeFilter(SipServerFilter filter) {
        filterPipeline.removeFilter(filter);
    }

    public List<SipServerFilter> getFilters() {
        return filterPipeline.getFilters();
    }

    @Override
    public <B> void process(BeanDefinition<B> beanDefinition, ExecutableMethod<B, ?> method) {
        routeRegistry.process(beanDefinition, method);
    }

    public void registerController(Object controller) {
        routeRegistry.registerController(controller);
    }

    public String resolveTransactionKey(SipRequest request) {
        return transactionManager.resolveTransactionKey(request);
    }

    public String resolveServerTransactionKey(SipRequest request) {
        return transactionManager.resolveServerTransactionKey(request);
    }

    /**
     * Dispatches a SIP request through the reactive filter chain, RFC 3261/3262 validation
     * and transaction state machine, and invokes the matching controller route.
     */
    public void dispatch(SipRequest request, Consumer<SipResponse> responseSender) {
        LOG.debug("Dispatching SIP request: {} {} (Call-ID: {})", request.getMethod(), request.getUri(), request.getCallId());

        long startNanos = System.nanoTime();
        String transportName = request.getTransport() != null ? request.getTransport().name().toLowerCase(Locale.ROOT) : "udp";
        String methodName = request.getMethodName();
        metrics.requestReceived(methodName, transportName);

        Consumer<SipResponse> instrumentedSender = wrapSenderWithMetrics(responseSender, methodName, transportName, startNanos);

        // RFC 3261 §17.2.2 / Timer J: Replay cached response for retransmitted non-INVITE requests
        SipResponse cachedResp = transactionManager.getCachedNonInviteResponse(request);
        if (cachedResp != null) {
            LOG.debug("Timer J: Replaying cached response for duplicate {} (Call-ID: {})", request.getMethod(), request.getCallId());
            instrumentedSender.accept(cachedResp);
            return;
        }

        SipFilterChain terminal = req -> executeTerminal(req, instrumentedSender);
        Publisher<SipResponse> chainPublisher = filterPipeline.execute(request, terminal);

        Flux.from(chainPublisher).subscribe(
                instrumentedSender::accept,
                error -> {
                    LOG.error("Unhandled error processing SIP request: {} {}", request.getMethod(), request.getUri(), error);
                    if (request.getMethod() != SipMethod.ACK) {
                        instrumentedSender.accept(SipResponse.serverError(request, "Internal Server Error"));
                    }
                }
        );
    }

    private Consumer<SipResponse> wrapSenderWithMetrics(Consumer<SipResponse> responseSender,
                                                        String methodName,
                                                        String transportName,
                                                        long startNanos) {
        if (responseSender instanceof SipMessageSender msgSender) {
            return new SipMessageSender() {
                @Override
                public void sendMessage(SipMessage message) {
                    if (message instanceof SipResponse resp) {
                        metrics.responseSent(methodName, resp.getStatusCode(), transportName);
                        metrics.requestDuration(methodName, resp.getStatusCode(), Duration.ofNanos(System.nanoTime() - startNanos));
                    }
                    msgSender.sendMessage(message);
                }
            };
        }
        return resp -> {
            metrics.responseSent(methodName, resp.getStatusCode(), transportName);
            metrics.requestDuration(methodName, resp.getStatusCode(), Duration.ofNanos(System.nanoTime() - startNanos));
            responseSender.accept(resp);
        };
    }

    private Publisher<SipResponse> executeTerminal(SipRequest request, Consumer<SipResponse> originalSender) {
        return Flux.create(sink -> {
            // 1. RFC 3261 §8.2 mandatory headers & Require validation
            SipRequestValidator.ValidationResult validation = validator.validate(request);
            if (!validation.valid()) {
                if (validation.errorResponse() != null) {
                    sink.next(validation.errorResponse());
                }
                sink.complete();
                return;
            }

            // 2. RFC 3261 §17.2.1 / §13.3.1.4: ACK confirms 3xx-6xx server tx or cancels 2xx Timer G/H
            if (request.getMethod() == SipMethod.ACK) {
                if (transactionManager.handleAckReceived(request)) {
                    sink.complete();
                    return;
                }
            }

            // 3. RFC 3262 PRACK validation & reliable provisional cancellation
            if (request.getMethod() == SipMethod.PRACK) {
                SipRequestValidator.RackValidation rackValidation = validator.parseRackHeader(request);
                if (!rackValidation.isValid()) {
                    sink.next(rackValidation.errorResponse());
                    sink.complete();
                    return;
                }
                if (!transactionManager.acknowledgeReliableProvisional(request, rackValidation.parsed())) {
                    sink.next(SipResponse.transactionDoesNotExist(request));
                    sink.complete();
                    return;
                }
            }

            // 4. RFC 3261 §9.2 CANCEL transaction matching & auto 487 Request Terminated
            if (request.getMethod() == SipMethod.CANCEL && configuration.isAutoCancelEnabled()) {
                if (handleAutoCancel(request, sink)) {
                    return;
                }
            }

            // 5. Track pending INVITE transaction (dedupe & RFC 3261 §14.2 glare)
            PendingServerTransaction activeTx = null;
            if (request.getMethod() == SipMethod.INVITE) {
                activeTx = registerOrDedupeInvite(request, originalSender, sink);
                if (activeTx == null) {
                    return;
                }
            }

            // 6. Auto 100 Trying timer for INVITE (RFC 3261 §17.2.1)
            AtomicBoolean responseEmitted = new AtomicBoolean(false);
            Disposable tryingTimer = transactionManager.scheduleAuto100Trying(request, activeTx, responseEmitted, sink::next);

            final PendingServerTransaction txRef = activeTx;
            sink.onCancel(() -> {
                if (tryingTimer != null) tryingTimer.dispose();
                transactionManager.removePendingTransaction(txRef);
                transactionManager.cancelReliableProvisional(request.getCallId());
            });

            Consumer<SipResponse> terminalSender = buildTerminalSender(request, originalSender, txRef, tryingTimer, responseEmitted, sink);

            // 7. Route resolution
            SipRoute matchedRoute = routeRegistry.matchRoute(request, sessionManager);
            if (matchedRoute == null) {
                handleUnmatchedRoute(request, txRef, tryingTimer, terminalSender, sink);
                return;
            }

            // 8. Controller invocation
            try {
                Object result = matchedRoute.invoke(request, sessionManager);
                handleResult(request, result, terminalSender, tryingTimer, txRef, sink);
            } catch (Throwable t) {
                if (tryingTimer != null) tryingTimer.dispose();
                handleDispatchError(t, request, terminalSender, () -> {
                    transactionManager.removePendingTransaction(txRef);
                    sink.complete();
                });
            }
        });
    }

    private boolean handleAutoCancel(SipRequest request, FluxSink<SipResponse> sink) {
        PendingServerTransaction pendingTx = transactionManager.removeMatchingPendingInviteForCancel(request);
        if (pendingTx == null || pendingTx.isFinalResponseSent()) {
            LOG.warn("Received CANCEL for non-existent or completed transaction: Call-ID={}, CSeq={}",
                    request.getCallId(), request.getCSeq());
            metrics.requestRejected("transaction_does_not_exist");
            sink.next(SipResponse.transactionDoesNotExist(request));
            sink.complete();
            return true;
        }

        LOG.info("Matching pending INVITE transaction found for CANCEL: Call-ID={}. Cancelling transaction.", request.getCallId());
        if (pendingTx.cancel()) {
            transactionManager.cancelReliableProvisional(request.getCallId());
            SipResponse cancelOk = SipResponse.ok(request);
            transactionManager.cacheNonInviteResponseIfApplicable(request, cancelOk);
            sink.next(cancelOk);
            sink.complete();

            SipResponse terminated = SipResponse.requestTerminated(pendingTx.getRequest());
            SipResponse lastProv = pendingTx.getLastProvisionalResponse();
            if (lastProv != null && lastProv.getTo() != null && lastProv.getTo().contains("tag=")) {
                terminated.getHeaders().setTo(lastProv.getTo());
            }
            transactionManager.enterInviteCompletedState(pendingTx.getRequest(), terminated, pendingTx.getOriginalSender());
            pendingTx.getOriginalSender().accept(terminated);

            if (sessionManager != null) {
                SipSession session = sessionManager.getSession(request.getCallId());
                if (session != null) {
                    session.setState(SipSession.State.TERMINATED);
                }
            }

            SipRoute cancelRoute = routeRegistry.findMatchingRoute(request);
            if (cancelRoute != null) {
                try {
                    Object cancelResult = cancelRoute.invoke(request, sessionManager);
                    if (cancelResult instanceof Publisher<?> pub) {
                        Flux.from(pub).subscribe(
                                _ -> {},
                                err -> LOG.error("Error in async @OnCancel route: {}", err.getMessage(), err)
                        );
                    }
                } catch (Throwable t) {
                    LOG.error("Error executing @OnCancel route: {}", t.getMessage(), t);
                }
            }
            return true;
        }
        return false;
    }

    private PendingServerTransaction registerOrDedupeInvite(SipRequest request,
                                                            Consumer<SipResponse> originalSender,
                                                            FluxSink<SipResponse> sink) {
        String txKey = transactionManager.resolveTransactionKey(request);
        SipTransactionManager.CompletedInviteTransaction completedTx = transactionManager.findCompletedInvite(txKey);
        if (completedTx != null) {
            if (!completedTx.isConfirmed()) {
                LOG.debug("Replaying {} response for duplicate INVITE in Completed state (branch: {})",
                        completedTx.getResponse().getStatusCode(), txKey);
                originalSender.accept(completedTx.getResponse());
            }
            sink.complete();
            return null;
        }

        PendingServerTransaction existingTx = transactionManager.getPendingTransactions().get(txKey);
        if (existingTx != null) {
            replayLastProvisional(existingTx, txKey, originalSender);
            sink.complete();
            return null;
        }

        if (transactionManager.findProceedingInviteForCallId(request.getCallId()) != null) {
            LOG.warn("Second INVITE received while first INVITE is still pending for Call-ID: {}. Returning 500 with Retry-After per RFC 3261 §14.2",
                    request.getCallId());
            SipResponse err = SipResponse.serverError(request, "Server Internal Error");
            err.getHeaders().set(SipHeaders.RETRY_AFTER, String.valueOf(ThreadLocalRandom.current().nextInt(1, 11)));
            sink.next(err);
            sink.complete();
            return null;
        }

        PendingServerTransaction pendingTx = new PendingServerTransaction(txKey, request, originalSender);
        PendingServerTransaction raced = transactionManager.getPendingTransactions().putIfAbsent(txKey, pendingTx);
        if (raced != null) {
            replayLastProvisional(raced, txKey, originalSender);
            sink.complete();
            return null;
        }
        return pendingTx;
    }

    private static void replayLastProvisional(PendingServerTransaction tx, String txKey, Consumer<SipResponse> sender) {
        if (tx.getLastProvisionalResponse() != null) {
            LOG.debug("Retransmitting last provisional response {} for duplicate INVITE (branch: {})",
                    tx.getLastProvisionalResponse().getStatusCode(), txKey);
            sender.accept(tx.getLastProvisionalResponse());
        }
    }

    private Consumer<SipResponse> buildTerminalSender(SipRequest request,
                                                      Consumer<SipResponse> originalSender,
                                                      PendingServerTransaction activeTx,
                                                      Disposable tryingTimer,
                                                      AtomicBoolean responseEmitted,
                                                      FluxSink<SipResponse> sink) {
        return resp -> {
            responseEmitted.set(true);
            if (tryingTimer != null) tryingTimer.dispose();
            if (activeTx != null && activeTx.isCancelled()) {
                LOG.debug("Suppressing response {} for cancelled transaction Call-ID: {}", resp.getStatusCode(), request.getCallId());
                return;
            }
            if (resp.isFinal()) {
                transactionManager.cancelReliableProvisional(request.getCallId());
                transactionManager.cacheNonInviteResponseIfApplicable(request, resp);

                boolean isReliable = request.getTransport() != null && request.getTransport().isReliable();
                if (request.getMethod() == SipMethod.INVITE) {
                    if (resp.getStatusCode() >= 200 && resp.getStatusCode() < 300) {
                        if (configuration.isUas2xxRetransmitEnabled() && !isReliable) {
                            transactionManager.startTimerGAndH(request, resp, originalSender);
                        }
                    } else if (resp.getStatusCode() >= 300) {
                        transactionManager.enterInviteCompletedState(request, resp, originalSender);
                    }
                }

                if (activeTx != null) {
                    if (activeTx.markFinalResponseSent()) {
                        transactionManager.removePendingTransaction(activeTx);
                        sink.next(resp);
                    }
                } else {
                    sink.next(resp);
                }
            } else if (activeTx == null || (!activeTx.isCancelled() && !activeTx.isFinalResponseSent())) {
                if (activeTx != null) {
                    activeTx.setLastProvisionalResponse(resp);
                }
                transactionManager.trackReliableProvisionalIfApplicable(request, resp, originalSender);
                sink.next(resp);
            }
        };
    }

    private void handleUnmatchedRoute(SipRequest request,
                                      PendingServerTransaction activeTx,
                                      Disposable tryingTimer,
                                      Consumer<SipResponse> terminalSender,
                                      FluxSink<SipResponse> sink) {
        if (request.getMethod() == SipMethod.PRACK) {
            if ((sessionManager == null || sessionManager.getSession(request.getCallId()) == null)
                    && !transactionManager.hasActiveTransactionForCallId(request.getCallId())) {
                LOG.warn("PRACK received for unknown session/transaction Call-ID: {}", request.getCallId());
                terminalSender.accept(SipResponse.transactionDoesNotExist(request));
                sink.complete();
                return;
            }
            LOG.debug("Auto-responding 200 OK to PRACK for Call-ID: {}", request.getCallId());
            terminalSender.accept(SipResponse.ok(request));
            sink.complete();
            return;
        }
        if (tryingTimer != null) tryingTimer.dispose();
        handleNoRoute(request, terminalSender);
        transactionManager.removePendingTransaction(activeTx);
        sink.complete();
    }

    private void handleResult(SipRequest request,
                              Object result,
                              Consumer<SipResponse> responseSender,
                              Disposable timer,
                              PendingServerTransaction activeTx,
                              FluxSink<SipResponse> sink) {
        if (result == null) {
            if (timer != null) timer.dispose();
            transactionManager.removePendingTransaction(activeTx);
            sink.complete();
            return;
        }

        if (result instanceof SipResponse response) {
            responseSender.accept(response);
            sink.complete();
            return;
        }

        if (result instanceof Publisher<?> publisher) {
            Disposable sub = Flux.from(publisher).subscribe(
                    item -> {
                        if (item instanceof SipResponse r) {
                            responseSender.accept(r);
                        }
                    },
                    error -> {
                        if (timer != null) timer.dispose();
                        handleDispatchError(error, request, responseSender, () -> {
                            transactionManager.removePendingTransaction(activeTx);
                            sink.complete();
                        });
                    },
                    () -> {
                        if (timer != null) timer.dispose();
                        transactionManager.removePendingTransaction(activeTx);
                        sink.complete();
                    }
            );
            if (activeTx != null) {
                activeTx.addDisposable(sub);
            }
            return;
        }

        if (result instanceof CompletionStage<?> stage) {
            stage.whenComplete((item, error) -> {
                if (timer != null) timer.dispose();
                if (error != null) {
                    handleDispatchError(error, request, responseSender, () -> {
                        transactionManager.removePendingTransaction(activeTx);
                        sink.complete();
                    });
                } else if (item instanceof SipResponse r) {
                    responseSender.accept(r);
                    sink.complete();
                } else {
                    transactionManager.removePendingTransaction(activeTx);
                    sink.complete();
                }
            });
            return;
        }

        if (timer != null) timer.dispose();
        transactionManager.removePendingTransaction(activeTx);
        LOG.warn("Unrecognized return type from SIP handler: {}", result.getClass().getName());
        sink.complete();
    }

    private void handleDispatchError(Throwable error,
                                     SipRequest request,
                                     Consumer<SipResponse> responseSender,
                                     Runnable onComplete) {
        if (request.getMethod() == SipMethod.ACK) {
            LOG.warn("Error processing ACK for Call-ID: {}", request.getCallId(), error);
            onComplete.run();
            return;
        }

        Throwable unwrapped = error;
        while ((unwrapped instanceof java.util.concurrent.CompletionException
                || unwrapped instanceof java.lang.reflect.InvocationTargetException)
                && unwrapped.getCause() != null) {
            unwrapped = unwrapped.getCause();
        }
        final Throwable cause = unwrapped;

        SipErrorRoute bestRoute = routeRegistry.findBestErrorRoute(cause);
        if (bestRoute != null) {
            try {
                Object errResult = bestRoute.invoke(cause, request, sessionManager);
                if (errResult instanceof SipResponse resp) {
                    responseSender.accept(resp);
                    onComplete.run();
                    return;
                } else if (errResult instanceof Publisher<?> pub) {
                    Flux.from(pub).subscribe(
                            item -> {
                                if (item instanceof SipResponse r) responseSender.accept(r);
                            },
                            handlerErr -> {
                                LOG.error("Async @SipError handler failed for {}: {}", cause.getClass().getSimpleName(), handlerErr.getMessage(), handlerErr);
                                responseSender.accept(SipResponse.serverError(request, "Internal Server Error"));
                                onComplete.run();
                            },
                            onComplete
                    );
                    return;
                }
            } catch (Throwable handlerEx) {
                LOG.error("Exception executing @SipError handler for {}: {}", cause.getClass().getSimpleName(), handlerEx.getMessage(), handlerEx);
            }
        }

        LOG.error("Unhandled error processing SIP request: {} {}", request.getMethod(), request.getUri(), cause);
        if (cause instanceof IllegalArgumentException) {
            responseSender.accept(SipResponse.badRequest(request, "Bad Request"));
        } else {
            responseSender.accept(SipResponse.serverError(request, "Internal Server Error"));
        }
        onComplete.run();
    }

    private void handleNoRoute(SipRequest request, Consumer<SipResponse> responseSender) {
        if (request.getMethod() == SipMethod.ACK) {
            LOG.debug("Unmatched ACK received, dropping as per RFC 3261.");
            return;
        }

        String allowedMethods = routeRegistry.getAllowedMethods();
        if (request.getMethod() == null) {
            LOG.info("Unsupported extension method {} for URI: {}", request.getMethodName(), request.getUri());
            metrics.requestRejected("not_implemented");
            responseSender.accept(SipResponse.notImplemented(request, allowedMethods));
            return;
        }
        if (request.getMethod() == SipMethod.OPTIONS) {
            SipResponse ok = SipResponse.ok(request);
            ok.getHeaders().set(SipHeaders.ALLOW, allowedMethods);
            responseSender.accept(ok);
            return;
        }

        metrics.requestRejected("no_route");
        if (routeRegistry.hasUriMatch(request)) {
            LOG.info("Method {} not allowed for URI: {}", request.getMethod(), request.getUri());
            metrics.requestRejected("method_not_allowed");
            responseSender.accept(SipResponse.methodNotAllowed(request, allowedMethods));
            return;
        }

        LOG.info("No matching route found for SIP request: {} {}", request.getMethod(), request.getUri());
        metrics.requestRejected("not_found");
        responseSender.accept(SipResponse.notFound(request));
    }

    public List<SipRoute> getRoutes() {
        return routeRegistry.getRoutes();
    }

    public List<SipErrorRoute> getErrorRoutes() {
        return routeRegistry.getErrorRoutes();
    }

    public String getAllowedMethods() {
        return routeRegistry.getAllowedMethods();
    }

    public SipMetrics getMetrics() {
        return metrics;
    }

    public int getPendingTransactionCount() {
        return transactionManager.getPendingTransactionCount();
    }

    public int getCompletedInviteCount() {
        return transactionManager.getCompletedInviteCount();
    }

    public int getPendingReliableResponseCount() {
        return transactionManager.getPendingReliableProvisionalCount();
    }

    public boolean hasPendingReliableResponse(String callId) {
        return transactionManager.hasPendingReliableProvisional(callId);
    }

    public int getPending2xxRetransmissionCount() {
        return transactionManager.getPending2xxRetransmissionCount();
    }

    public boolean hasPending2xxRetransmission(String callId) {
        return transactionManager.hasPending2xxRetransmission(callId);
    }

    public int getNonInviteCachedResponseCount() {
        return transactionManager.getNonInviteResponseCacheSize();
    }

    public void clearTimerCaches() {
        transactionManager.clearTimerCaches();
    }
}
