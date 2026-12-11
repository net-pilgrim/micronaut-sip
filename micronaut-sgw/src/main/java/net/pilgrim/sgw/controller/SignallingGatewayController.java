package net.pilgrim.sgw.controller;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.*;
import net.pilgrim.sgw.scp.ScpService;
import net.pilgrim.sgw.serialization.TcapSerializer;
import net.pilgrim.sgw.serialization.TcapSerializerRegistry;
import net.pilgrim.sgw.service.TcapDialogueManager;
import net.pilgrim.sgw.service.TcapDialogueSession;
import net.pilgrim.sgw.service.TcapSimulationHandler;
import net.pilgrim.sip.annotation.*;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.session.SipSession;
import net.pilgrim.sip.transport.SipNettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.Predicate;

/**
 * Reactive SIP Controller acting as a Signalling Gateway (SGW) simulating TCAP over SIP.
 * Delegates SIP/TCAP message formatting and server-initiated INFO push to {@link SgwSipMessageSupport},
 * and SCP voice-call interworking to {@link SgwScpCallHandler}.
 */
@Requires(property = "sgw.enabled", notEquals = "false", defaultValue = "true")
@SipController
@Singleton
public class SignallingGatewayController {

    private static final Logger LOG = LoggerFactory.getLogger(SignallingGatewayController.class);

    private final TcapDialogueManager dialogueManager;
    private final TcapSimulationHandler simulationHandler;
    private final TcapSerializerRegistry serializerRegistry;
    private final SignallingGatewayConfiguration config;
    private final ScpService scpService;
    private final SgwSipMessageSupport messageSupport;
    private final SgwScpCallHandler scpCallHandler;

    @Inject
    public SignallingGatewayController(TcapDialogueManager dialogueManager,
                                       TcapSimulationHandler simulationHandler,
                                       @Nullable TcapSerializerRegistry serializerRegistry,
                                       @Nullable SignallingGatewayConfiguration config,
                                       @Nullable SipNettyServer sipServer,
                                       @Nullable ScpService scpService) {
        this.dialogueManager = dialogueManager;
        this.simulationHandler = simulationHandler;
        this.config = config != null ? config : new SignallingGatewayConfiguration();
        this.serializerRegistry = serializerRegistry != null ? serializerRegistry : new TcapSerializerRegistry();
        this.scpService = scpService;
        this.messageSupport = new SgwSipMessageSupport(this.dialogueManager, this.serializerRegistry, this.config, sipServer);
        this.scpCallHandler = new SgwScpCallHandler(this.config, this.scpService, this.messageSupport);
    }

    // ==========================================
    // INVITE Handlers (TC_BEGIN & SCP Triggers)
    // ==========================================

    @OnInvite("sgw")
    public Mono<SipResponse> onSgwInvite(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleInvite(request, callId, session);
    }

    @OnInvite("tcap")
    public Mono<SipResponse> onTcapInvite(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleInvite(request, callId, session);
    }

    @OnInvite("scp-call")
    public Mono<SipResponse> onScpCallInvite(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return scpCallHandler.handleScpVoiceCall(request, callId);
    }

    @OnInvite("in-service")
    public Mono<SipResponse> onInServiceInvite(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return scpCallHandler.handleScpVoiceCall(request, callId);
    }

    private Mono<SipResponse> handleInvite(SipRequest request, String callId, SipSession session) {
        LOG.info("Received SGW INVITE for Call-ID: {} from: {} to: {}", callId, request.getFrom(), request.getTo());

        byte[] rawBody = request.getBody();
        if (rawBody == null || rawBody.length == 0) {
            LOG.warn("Rejecting SGW INVITE (missing body) for Call-ID: {}", callId);
            return Mono.just(SipResponse.badRequest(request, "Missing TCAP body (expected TC_BEGIN)"));
        }

        final TcapMessage tcapMsg;
        try {
            TcapSerializer reqSerializer = serializerRegistry.resolveForRequest(request);
            tcapMsg = reqSerializer.decode(rawBody);
        } catch (IllegalArgumentException e) {
            LOG.warn("Failed decoding TCAP payload from INVITE for Call-ID: {}: {}", callId, e.getMessage());
            return Mono.just(SipResponse.badRequest(request, "Malformed TCAP payload: " + e.getMessage()));
        }

        if (tcapMsg.getType() != TcapMessageType.TC_BEGIN) {
            LOG.warn("Unexpected TCAP type {} in INVITE for Call-ID: {}", tcapMsg.getType(), callId);
            return Mono.just(SipResponse.badRequest(request, "Expected TC_BEGIN in INVITE payload, got: " + tcapMsg.getType()));
        }
        if (tcapMsg.getOtid() == null || tcapMsg.getOtid().isBlank()) {
            LOG.warn("Missing mandatory otid in TC_BEGIN for Call-ID: {}", callId);
            return Mono.just(SipResponse.badRequest(request, "Missing mandatory 'otid' in TC_BEGIN payload"));
        }

        String appContext = Optional.ofNullable(tcapMsg.getDialogue())
                .map(TcapDialoguePortion::getApplicationContext)
                .filter(Predicate.not(String::isBlank))
                .orElse(config.getDefaultApplicationContext());

        TcapDialogueSession dialogueSession = dialogueManager.createSession(
                callId, tcapMsg.getOtid(), appContext, request.getRemoteAddress(), request, null);
        dialogueSession.recordMessage(tcapMsg);

        Mono<List<TcapComponent>> componentsMono = resolveInviteComponents(tcapMsg, dialogueSession);
        return componentsMono.map(respComponents -> buildInviteResponse(request, callId, session, tcapMsg, dialogueSession, appContext, respComponents));
    }

    private Mono<List<TcapComponent>> resolveInviteComponents(TcapMessage tcapMsg, TcapDialogueSession dialogueSession) {
        if (config.isScpEnabled() && scpService != null) {
            String called = extractParam(tcapMsg, "calledPartyNumber", "33612345678");
            String calling = extractParam(tcapMsg, "callingPartyNumber", "33698765432");
            int sk = extractIntParam(tcapMsg, "serviceKey", config.getScpServiceKey());
            return scpService.queryScp(sk, called, calling)
                    .map(TcapMessage::getComponents)
                    .switchIfEmpty(Mono.fromSupplier(() -> simulationHandler.processComponents(tcapMsg.getComponents(), dialogueSession)))
                    .onErrorResume(e -> {
                        LOG.warn("External SCP query failed ({}), falling back to local simulation", e.getMessage());
                        return Mono.just(simulationHandler.processComponents(tcapMsg.getComponents(), dialogueSession));
                    });
        }
        return Mono.just(simulationHandler.processComponents(tcapMsg.getComponents(), dialogueSession));
    }

    private SipResponse buildInviteResponse(SipRequest request,
                                            String callId,
                                            SipSession session,
                                            TcapMessage tcapMsg,
                                            TcapDialogueSession dialogueSession,
                                            String appContext,
                                            List<TcapComponent> respComponents) {
        boolean abortRequested = isAbortRequested(tcapMsg);
        TcapMessage responseMsg;
        if (abortRequested) {
            dialogueManager.abortSession(callId, "simulatedAbort");
            responseMsg = TcapMessage.abort(dialogueSession.getServerDtid(), "simulatedAbort", "user");
        } else {
            responseMsg = TcapMessage.continueDialogue(dialogueSession.getServerDtid(), dialogueSession.getClientOtid(), respComponents);
            responseMsg.setDialogue(new TcapDialoguePortion(appContext));
        }
        dialogueSession.recordMessage(responseMsg);

        SipResponse ok = messageSupport.buildTcapOkResponse(request, responseMsg);
        ok.getHeaders().setContact(messageSupport.buildContactUri(request, "sgw"));
        ok.getHeaders().set("X-TCAP-Session-ID", dialogueSession.getDialogueId());
        ok.getHeaders().set("X-TCAP-Server-DTID", dialogueSession.getServerDtid());
        dialogueSession.setOriginalOk(ok);

        if (session != null) {
            session.handleInvite(request, null);
            session.setState(SipSession.State.EARLY);
            session.setAttribute("originalInvite", request);
            session.setAttribute("originalOk", ok);
            session.setAttribute("tcapSession", dialogueSession);
        }

        boolean clientPushRequested = request.getHeaders().contains("X-TCAP-Server-Push")
                || "info".equalsIgnoreCase(request.getHeaders().get("X-TCAP-Delivery"))
                || config.getDeliveryMode() == SignallingGatewayConfiguration.DeliveryMode.SERVER_INFO;
        if (clientPushRequested && !abortRequested) {
            dialogueSession.setAttribute("pendingServerPush", true);
        }
        return ok;
    }

    // ==========================================
    // ACK, INFO, BYE, CANCEL, OPTIONS, MESSAGE
    // ==========================================

    @OnAck("sgw")
    public void onSgwAck(SipRequest request, @SipCallId String callId, SipSession session) {
        handleAck(request, callId, session);
    }

    @OnAck("tcap")
    public void onTcapAck(SipRequest request, @SipCallId String callId, SipSession session) {
        handleAck(request, callId, session);
    }

    private void handleAck(SipRequest request, String callId, SipSession session) {
        LOG.info("Received ACK for SGW Call-ID: {}", callId);
        if (session != null) session.handleAck(request, null);
        dialogueManager.findByCallId(callId).ifPresent(dialogueSession -> {
            dialogueSession.touch();
            if (Boolean.TRUE.equals(dialogueSession.getAttribute("pendingServerPush"))) {
                dialogueSession.setAttribute("pendingServerPush", false);
                messageSupport.emitServerInitiatedInfo(dialogueSession);
            }
        });
    }

    @OnInfo("sgw")
    public Mono<SipResponse> onSgwInfo(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleInfo(request, callId);
    }

    @OnInfo("tcap")
    public Mono<SipResponse> onTcapInfo(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleInfo(request, callId);
    }

    private Mono<SipResponse> handleInfo(SipRequest request, String callId) {
        LOG.info("Received SGW INFO for Call-ID: {}", callId);
        Optional<TcapDialogueSession> sessionOpt = dialogueManager.findByCallId(callId);
        if (sessionOpt.isEmpty()) {
            LOG.warn("SGW INFO received for non-existent dialogue Call-ID: {}", callId);
            SipResponse resp = messageSupport.buildTcapOkResponse(request, TcapMessage.abort(null, "unrecognizedTxId"));
            resp.getHeaders().set("X-TCAP-Error", "unrecognizedTxId");
            return Mono.just(resp);
        }

        TcapDialogueSession dialogueSession = sessionOpt.get();
        if (dialogueSession.isTerminated()) {
            LOG.warn("SGW INFO received for terminated dialogue Call-ID: {}", callId);
            return Mono.just(messageSupport.buildTcapOkResponse(request,
                    TcapMessage.abort(dialogueSession.getServerDtid(), "dialogueTerminated")));
        }

        byte[] rawBody = request.getBody();
        if (rawBody == null || rawBody.length == 0) {
            return Mono.just(SipResponse.badRequest(request, "Missing TCAP body in INFO"));
        }

        final TcapMessage incomingMsg;
        try {
            incomingMsg = serializerRegistry.resolveForRequest(request).decode(rawBody);
        } catch (IllegalArgumentException e) {
            return Mono.just(SipResponse.badRequest(request, "Malformed TCAP payload: " + e.getMessage()));
        }
        dialogueSession.recordMessage(incomingMsg);

        if (incomingMsg.getType() == TcapMessageType.TC_ABORT) {
            dialogueManager.abortSession(callId, incomingMsg.getAbortReason());
            return Mono.just(messageSupport.buildTcapOkResponse(request,
                    TcapMessage.abort(dialogueSession.getServerDtid(), "peerAbortedAck", "provider")));
        }
        if (incomingMsg.getType() == TcapMessageType.TC_END) {
            dialogueManager.terminateSession(callId);
            return Mono.just(messageSupport.buildTcapOkResponse(request,
                    TcapMessage.end(dialogueSession.getClientOtid(), Collections.emptyList())));
        }
        if (incomingMsg.getType() != TcapMessageType.TC_CONTINUE) {
            return Mono.just(SipResponse.badRequest(request, "Expected TC_CONTINUE in INFO payload, got: " + incomingMsg.getType()));
        }
        if (incomingMsg.getDtid() != null && !incomingMsg.getDtid().isBlank()
                && !incomingMsg.getDtid().equals(dialogueSession.getServerDtid())) {
            SipResponse resp = messageSupport.buildTcapOkResponse(request, TcapMessage.abort(incomingMsg.getDtid(), "unrecognizedTxId"));
            resp.getHeaders().set("X-TCAP-Error", "unrecognizedTxId");
            return Mono.just(resp);
        }

        List<TcapComponent> respComponents = simulationHandler.processComponents(incomingMsg.getComponents(), dialogueSession);
        TcapMessage responseMsg;
        if (isAbortRequested(incomingMsg)) {
            dialogueManager.abortSession(callId, "simulatedAbort");
            responseMsg = TcapMessage.abort(dialogueSession.getServerDtid(), "simulatedAbort", "user");
        } else {
            responseMsg = TcapMessage.continueDialogue(dialogueSession.getServerDtid(), dialogueSession.getClientOtid(), respComponents);
        }
        dialogueSession.recordMessage(responseMsg);

        SipResponse ok = messageSupport.buildTcapOkResponse(request, responseMsg);
        ok.getHeaders().set("X-TCAP-Session-ID", dialogueSession.getDialogueId());
        return Mono.just(ok);
    }

    @OnBye("sgw")
    public Mono<SipResponse> onSgwBye(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleBye(request, callId, session);
    }

    @OnBye("tcap")
    public Mono<SipResponse> onTcapBye(SipRequest request, @SipCallId String callId, @SipBody String body, SipSession session) {
        return handleBye(request, callId, session);
    }

    private Mono<SipResponse> handleBye(SipRequest request, String callId, SipSession session) {
        LOG.info("Received SGW BYE for Call-ID: {}", callId);
        Optional<TcapDialogueSession> sessionOpt = dialogueManager.terminateSession(callId);
        if (session != null) {
            session.handleBye(request);
            session.setState(SipSession.State.TERMINATED);
        }

        String clientOtid = sessionOpt.map(TcapDialogueSession::getClientOtid).orElse("");
        List<TcapComponent> finalComponents = Collections.emptyList();
        byte[] rawBody = request.getBody();
        if (rawBody != null && rawBody.length > 0) {
            try {
                TcapMessage endMsg = serializerRegistry.resolveForRequest(request).decode(rawBody);
                sessionOpt.ifPresent(s -> s.recordMessage(endMsg));
                if (endMsg.getComponents() != null && !endMsg.getComponents().isEmpty() && sessionOpt.isPresent()) {
                    finalComponents = simulationHandler.processComponents(endMsg.getComponents(), sessionOpt.get());
                }
            } catch (Exception e) {
                LOG.debug("BYE body could not be parsed as TCAP payload: {}", e.getMessage());
            }
        }

        SipResponse ok = messageSupport.buildTcapOkResponse(request, TcapMessage.end(clientOtid, finalComponents));
        ok.getHeaders().set("X-TCAP-Status", "TERMINATED");
        return Mono.just(ok);
    }

    @OnCancel("sgw")
    public void onSgwCancel(SipRequest request, @SipCallId String callId, SipSession session) {
        handleCancel(request, callId, session);
    }

    @OnCancel("tcap")
    public void onTcapCancel(SipRequest request, @SipCallId String callId, SipSession session) {
        handleCancel(request, callId, session);
    }

    private void handleCancel(SipRequest request, String callId, SipSession session) {
        LOG.info("Received SGW CANCEL for Call-ID: {}", callId);
        dialogueManager.abortSession(callId, "callCancelled");
        if (session != null) session.handleCancel(request);
    }

    @OnOptions("sgw")
    public SipResponse onSgwOptions(SipRequest request) { return handleOptions(request); }

    @OnOptions("tcap")
    public SipResponse onTcapOptions(SipRequest request) { return handleOptions(request); }

    private SipResponse handleOptions(SipRequest request) {
        SipResponse response = SipResponse.ok(request);
        response.getHeaders().set(SipHeaders.ALLOW, "INVITE, ACK, BYE, CANCEL, INFO, OPTIONS, MESSAGE");
        response.getHeaders().set(SipHeaders.ACCEPT, serializerRegistry.acceptHeaderValue());
        response.getHeaders().set("X-Gateway-Role", "Signalling-Gateway-TCAP-over-SIP");
        return response;
    }

    @OnMessage("sgw")
    public Mono<SipResponse> onSgwMessage(SipRequest request, @SipCallId String callId, @SipBody String body) {
        return handleMessage(request, callId);
    }

    @OnMessage("tcap")
    public Mono<SipResponse> onTcapMessage(SipRequest request, @SipCallId String callId, @SipBody String body) {
        return handleMessage(request, callId);
    }

    private Mono<SipResponse> handleMessage(SipRequest request, String callId) {
        LOG.info("Received SGW MESSAGE for Call-ID: {}", callId);
        byte[] rawBody = request.getBody();
        if (rawBody == null || rawBody.length == 0) {
            return Mono.just(SipResponse.badRequest(request, "Missing TCAP payload in MESSAGE"));
        }
        try {
            TcapMessage incoming = serializerRegistry.resolveForRequest(request).decode(rawBody);
            List<TcapComponent> results = simulationHandler.processComponents(incoming.getComponents(), null);
            String appCtx = incoming.getDialogue() != null
                    ? incoming.getDialogue().getApplicationContext()
                    : config.getDefaultApplicationContext();
            return Mono.just(messageSupport.buildTcapOkResponse(request, TcapMessage.uni(appCtx, results)));
        } catch (Exception e) {
            return Mono.just(SipResponse.badRequest(request, "Failed processing TCAP MESSAGE: " + e.getMessage()));
        }
    }

    public boolean sendServerInfo(String callId, TcapMessage message) {
        return messageSupport.sendServerInfo(callId, message);
    }

    public TcapDialogueManager getDialogueManager() { return dialogueManager; }
    public TcapSimulationHandler getSimulationHandler() { return simulationHandler; }

    private static boolean isAbortRequested(TcapMessage msg) {
        return msg.getComponents() != null && msg.getComponents().stream()
                .anyMatch(c -> c.getParameters() != null && Boolean.TRUE.equals(c.getParameters().get("simulateAbort")));
    }

    private static String extractParam(TcapMessage msg, String key, String defaultVal) {
        if (msg == null || msg.getComponents() == null) return defaultVal;
        for (TcapComponent c : msg.getComponents()) {
            if (c.getParameters() != null && c.getParameters().containsKey(key)) {
                return Objects.toString(c.getParameters().get(key), defaultVal);
            }
        }
        return defaultVal;
    }

    private static int extractIntParam(TcapMessage msg, String key, int defaultVal) {
        if (msg == null || msg.getComponents() == null) return defaultVal;
        for (TcapComponent c : msg.getComponents()) {
            if (c.getParameters() != null && c.getParameters().get(key) instanceof Number n) {
                return n.intValue();
            }
        }
        return defaultVal;
    }
}
