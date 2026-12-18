package net.pilgrim.sgw.controller;

import net.pilgrim.sgw.config.SignallingGatewayConfiguration;
import net.pilgrim.sgw.model.TcapComponent;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.scp.ScpService;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Coordinates IN/CAMEL SCP voice call interworking ({@code sip:scp-call@}, {@code sip:in-service@}),
 * translating SCP instructions ({@code PlayAnnouncement}, {@code Connect}, {@code ReleaseCall})
 * into SIP 302 redirects or 603 declines.
 */
final class SgwScpCallHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SgwScpCallHandler.class);

    private final SignallingGatewayConfiguration config;
    private final ScpService scpService;
    private final SgwSipMessageSupport messageSupport;

    SgwScpCallHandler(SignallingGatewayConfiguration config,
                      ScpService scpService,
                      SgwSipMessageSupport messageSupport) {
        this.config = config;
        this.scpService = scpService;
        this.messageSupport = messageSupport;
    }

    Mono<SipResponse> handleScpVoiceCall(SipRequest request, String callId) {
        LOG.info("Received SCP Voice Call trigger for Call-ID: {} from: {} to: {}", callId, request.getFrom(), request.getTo());

        String calledNumber = extractUserFromUri(request.getTo());
        String callingNumber = extractUserFromUri(request.getFrom());
        int serviceKey = config.getScpServiceKey();

        Mono<TcapMessage> scpResponseMono;
        if (config.isScpEnabled() && scpService != null) {
            scpResponseMono = scpService.queryScp(serviceKey, calledNumber, callingNumber)
                    .switchIfEmpty(Mono.fromSupplier(() -> createMockScpPlayAnnouncement(serviceKey, calledNumber)))
                    .onErrorResume(e -> {
                        LOG.warn("External SCP query failed ({}), falling back to simulated announcement", e.getMessage());
                        return Mono.just(createMockScpPlayAnnouncement(serviceKey, calledNumber));
                    });
        } else {
            scpResponseMono = Mono.just(createMockScpPlayAnnouncement(serviceKey, calledNumber));
        }

        return scpResponseMono.map(scpMsg -> translateInstruction(request, callId, scpMsg));
    }

    private SipResponse translateInstruction(SipRequest request, String callId, TcapMessage scpMsg) {
        ScpService.ScpInstruction instruction = scpService != null
                ? scpService.parseInstruction(scpMsg)
                : new ScpService.ScpInstruction(ScpService.ScpInstruction.Action.PLAY_ANNOUNCEMENT, "101", 101);

        LOG.info("Processing SCP instruction: action={}, target={}, code={} for Call-ID: {}",
                instruction.action(), instruction.target(), instruction.code(), callId);

        return switch (instruction.action()) {
            case PLAY_ANNOUNCEMENT -> {
                String playPrompt = (instruction.code() > 0 && instruction.code() < 100)
                        ? "builtin:tone:440,2000"
                        : "classpath:prompts/welcome.wav";
                SipResponse redirect = request.createResponse(302, "Moved Temporarily");
                redirect.getHeaders().setContact(messageSupport.buildAnncRedirectUri(request, playPrompt));
                redirect.getHeaders().set("X-SCP-Action", "PlayAnnouncement");
                redirect.getHeaders().set("X-SCP-Message-ID", String.valueOf(instruction.code()));
                yield redirect;
            }
            case CONNECT -> {
                SipResponse redirect = request.createResponse(302, "Moved Temporarily");
                redirect.getHeaders().setContact(messageSupport.buildConnectRedirectUri(request, instruction.target()));
                redirect.getHeaders().set("X-SCP-Action", "Connect");
                redirect.getHeaders().set("X-SCP-Destination", instruction.target());
                yield redirect;
            }
            case RELEASE_CALL -> {
                SipResponse decline = request.createResponse(603, "Decline");
                decline.getHeaders().set("X-SCP-Action", "ReleaseCall");
                decline.getHeaders().set("Reason", "Q.850;cause=" + instruction.code() + ";text=\"SCP ReleaseCall\"");
                yield decline;
            }
            default -> {
                // Redirect to the originally dialled target instead of returning an SDP-less 200 OK to INVITE
                SipResponse redirect = request.createResponse(302, "Moved Temporarily");
                redirect.getHeaders().setContact(messageSupport.buildConnectRedirectUri(request, extractUserFromUri(request.getTo())));
                redirect.getHeaders().set("X-SCP-Action", "Continue");
                yield redirect;
            }
        };
    }

    private static TcapMessage createMockScpPlayAnnouncement(int serviceKey, String calledNumber) {
        TcapComponent paComp = TcapComponent.invoke(1, "playAnnouncement", Map.of(
                "messageId", 101,
                "announcementText", "Welcome to the service",
                "numberOfLoops", 1,
                "duration", 10,
                "requestAnnouncementComplete", true
        ));
        return TcapMessage.continueDialogue("scp-mock-01", "ssp-call-01", List.of(paComp));
    }

    private static String extractUserFromUri(String header) {
        if (header == null) return "unknown";
        int start = header.indexOf("sip:");
        if (start != -1) {
            int at = header.indexOf("@", start);
            if (at != -1) return header.substring(start + 4, at);
        }
        return header;
    }
}
