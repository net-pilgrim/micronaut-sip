package net.pilgrim.sgw.controller;

import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.serialization.TcapSerializer;
import net.pilgrim.sgw.serialization.TcapSerializerRegistry;
import net.pilgrim.sgw.service.TcapDialogueManager;
import net.pilgrim.sgw.service.TcapDialogueSession;
import net.pilgrim.sip.config.SipServerConfiguration;
import net.pilgrim.sip.model.*;
import net.pilgrim.sip.transport.SipNettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.function.Predicate;

/**
 * Helper encapsulating SIP response formatting, Contact/Via URI resolution,
 * and server-initiated SIP INFO delivery for {@link SignallingGatewayController}.
 */
final class SgwSipMessageSupport {

    private static final Logger LOG = LoggerFactory.getLogger(SgwSipMessageSupport.class);

    private final TcapDialogueManager dialogueManager;
    private final TcapSerializerRegistry serializerRegistry;
    private final SignallingGatewayConfiguration config;
    private final SipNettyServer sipServer;

    SgwSipMessageSupport(TcapDialogueManager dialogueManager,
                         TcapSerializerRegistry serializerRegistry,
                         SignallingGatewayConfiguration config,
                         SipNettyServer sipServer) {
        this.dialogueManager = dialogueManager;
        this.serializerRegistry = serializerRegistry;
        this.config = config;
        this.sipServer = sipServer;
    }

    SipResponse buildTcapOkResponse(SipRequest request, TcapMessage message) {
        TcapSerializer serializer = serializerRegistry.resolveForResponse(request);
        byte[] encoded = serializer.encode(message);
        SipResponse ok = SipResponse.ok(request);
        ok.getHeaders().setContentType(serializer.contentType());
        ok.setBody(encoded);
        ok.getHeaders().setContentLength(encoded.length);
        return ok;
    }

    String buildContactUri(SipRequest request, String user) {
        String advertisedIp = resolveAdvertisedIp();
        int serverPort = resolveServerPort(request);
        return Optional.ofNullable(sipServer)
                .map(SipNettyServer::getTransportRegistry)
                .map(reg -> reg.formatContactUri(request, advertisedIp, serverPort, user))
                .orElseGet(() -> {
                    boolean isTls = request.getTransport() == SipTransport.TLS;
                    String scheme = isTls ? "sips" : "sip";
                    String transportParam = Optional.ofNullable(request.getTransport())
                            .filter(t -> t != SipTransport.UDP)
                            .map(t -> ";transport=" + t.name().toLowerCase(Locale.ROOT))
                            .orElse("");
                    return "<" + scheme + ":" + user + "@" + advertisedIp + ":" + serverPort + transportParam + ">";
                });
    }

    String buildAnncRedirectUri(SipRequest request, String playPrompt) {
        return formatRedirectUri(request, "annc", ";play=" + playPrompt);
    }

    String buildConnectRedirectUri(SipRequest request, String destination) {
        return formatRedirectUri(request, destination, "");
    }

    private String formatRedirectUri(SipRequest request, String user, String extraParams) {
        String hostPort = (config.getRedirectTarget() != null && !config.getRedirectTarget().isBlank())
                ? config.getRedirectTarget().trim()
                : resolveAdvertisedIp() + ":" + resolveServerPort(request);
        boolean isTls = request.getTransport() == SipTransport.TLS;
        String scheme = isTls ? "sips" : "sip";
        String transportParam = Optional.ofNullable(request.getTransport())
                .filter(t -> t != SipTransport.UDP && t != SipTransport.TLS)
                .map(t -> ";transport=" + t.name().toLowerCase(Locale.ROOT))
                .orElse("");
        return "<" + scheme + ":" + user + "@" + hostPort + extraParams + transportParam + ">";
    }

    boolean sendServerInfo(String callId, TcapMessage message) {
        Optional<TcapDialogueSession> sessionOpt = dialogueManager.findByCallId(callId);
        if (sessionOpt.isEmpty() || sipServer == null) {
            LOG.warn("Cannot send server-initiated INFO: dialogue or SIP server unavailable for Call-ID: {}", callId);
            return false;
        }

        TcapDialogueSession session = sessionOpt.get();
        SipRequest origInvite = session.getOriginalInvite();
        SipResponse origOk = session.getOriginalOk();
        if (origInvite == null || origOk == null) {
            LOG.warn("Cannot send server-initiated INFO: missing original dialog records for Call-ID: {}", callId);
            return false;
        }

        try {
            SipUri targetUri = Optional.ofNullable(origInvite.getContact())
                    .filter(Predicate.not(String::isEmpty))
                    .map(SipUri::extractUri)
                    .or(() -> Optional.ofNullable(origInvite.getFrom()).map(SipUri::extractUri))
                    .orElseGet(origInvite::getUri);

            SipRequest info = new SipRequest(SipMethod.INFO, targetUri);
            info.setRemoteAddress(session.getRemoteAddress());
            info.setTransport(origInvite.getTransport() != null ? origInvite.getTransport() : SipTransport.UDP);

            info.getHeaders().setTo(origInvite.getFrom());
            info.getHeaders().setFrom(origOk.getTo());
            info.getHeaders().setCallId(callId);
            info.getHeaders().setCSeq(session.nextServerCSeq() + " INFO");
            info.getHeaders().setMaxForwards(70);

            TcapSerializer serializer = serializerRegistry.resolveForResponse(origInvite);
            byte[] encodedBody = serializer.encode(message);
            info.getHeaders().setContentType(serializer.contentType());
            info.setBody(encodedBody);
            info.getHeaders().setContentLength(encodedBody.length);

            String host = resolveAdvertisedIp();
            int port = resolveServerPort(origInvite);
            String proto = Optional.ofNullable(origInvite.getTransport()).map(Enum::name).orElse("UDP");
            String branch = "z9hG4bK-sgw-info-" + UUID.randomUUID().toString().substring(0, 8);
            info.getHeaders().set(SipHeaders.VIA, "SIP/2.0/" + proto + " " + host + ":" + port + ";branch=" + branch + ";rport");
            for (String rr : origInvite.getHeaders().getAll(SipHeaders.RECORD_ROUTE)) {
                info.getHeaders().add(SipHeaders.ROUTE, rr);
            }

            session.recordMessage(message);
            LOG.info("Sending server-initiated INFO for Call-ID: {} to {}", callId, targetUri);
            sipServer.send(info, session.getRemoteAddress());
            return true;
        } catch (Exception e) {
            LOG.warn("Failed sending server-initiated INFO for Call-ID: {}: {}", callId, e.getMessage(), e);
            return false;
        }
    }

    void emitServerInitiatedInfo(TcapDialogueSession session) {
        TcapComponent comp = TcapComponent.returnResult(
                100,
                "serverPushNotification",
                Map.of("serverStatus", "READY", "timestamp", System.currentTimeMillis())
        );
        TcapMessage serverMsg = TcapMessage.continueDialogue(
                session.getServerDtid(),
                session.getClientOtid(),
                List.of(comp)
        );
        sendServerInfo(session.getSipCallId(), serverMsg);
    }

    String resolveAdvertisedIp() {
        return Optional.ofNullable(config.getAdvertisedIp())
                .filter(Predicate.not(String::isBlank))
                .or(() -> Optional.ofNullable(sipServer)
                        .map(SipNettyServer::getConfiguration)
                        .map(SipServerConfiguration::resolveAdvertisedIp))
                .orElse("127.0.0.1");
    }

    private int resolveServerPort(SipRequest request) {
        return Optional.ofNullable(sipServer)
                .map(SipNettyServer::getTransportRegistry)
                .map(reg -> reg.resolveServerPort(request, sipServer.getConfiguration()))
                .orElseGet(() -> (request.getTransport() == SipTransport.TCP)
                        ? Optional.ofNullable(sipServer).map(SipNettyServer::getTcpPort).orElse(5060)
                        : Optional.ofNullable(sipServer).map(SipNettyServer::getUdpPort).orElse(5060));
    }
}
