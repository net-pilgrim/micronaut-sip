package net.pilgrim.msml.server;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import net.pilgrim.msml.builder.MsmlBuilder;
import net.pilgrim.msml.builder.MsmlSerializer;
import net.pilgrim.msml.engine.MsmlMediaEngine;
import net.pilgrim.msml.model.MsmlCommand;
import net.pilgrim.msml.model.MsmlDocument;
import net.pilgrim.msml.model.result.MsmlEvent;
import net.pilgrim.msml.model.result.MsmlResult;
import net.pilgrim.msml.parser.MsmlParseException;
import net.pilgrim.msml.parser.MsmlParser;
import net.pilgrim.sip.annotation.*;
import net.pilgrim.sip.client.ReactiveSipClient;
import net.pilgrim.sip.model.SipMethod;
import net.pilgrim.sip.model.SipRequest;
import net.pilgrim.sip.model.SipResponse;
import net.pilgrim.sip.rtp.codec.RtpCodecRegistry;
import net.pilgrim.sip.rtp.media.RtpMediaManager;
import net.pilgrim.sip.rtp.media.RtpMediaSession;
import net.pilgrim.sip.sdp.SdpMessage;
import net.pilgrim.sip.sdp.SdpNegotiator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SIP controller for RFC 5707 Media Server Markup Language (MSML) server endpoints.
 * <p>
 * Handles mid-dialog MSML commands via SIP INFO requests, establishes media sessions
 * via SIP INVITE, and dispatches execution to {@link MsmlMediaEngine}.
 */
@Requires(property = "msml.enabled", notEquals = "false", defaultValue = "true")
@SipController("msml")
@Singleton
public class MsmlServerController {

    private static final Logger LOG = LoggerFactory.getLogger(MsmlServerController.class);
    private static final RtpCodecRegistry CODEC_REGISTRY = RtpCodecRegistry.withG711Defaults();

    private final MsmlMediaEngine mediaEngine;
    private final MsmlParser parser;
    private final RtpMediaManager rtpMediaManager;
    private final SdpNegotiator sdpNegotiator;
    private final ReactiveSipClient sipClient;

    private final Map<String, CallDialogState> callDialogs = new ConcurrentHashMap<>();
    private final Map<String, String> dialogToCallId = new ConcurrentHashMap<>();

    @Inject
    public MsmlServerController(MsmlMediaEngine mediaEngine,
                                @Nullable MsmlParser parser,
                                RtpMediaManager rtpMediaManager,
                                @Nullable SdpNegotiator sdpNegotiator,
                                @Nullable ReactiveSipClient sipClient) {
        this.mediaEngine = mediaEngine;
        this.parser = parser != null ? parser : new MsmlParser();
        this.rtpMediaManager = rtpMediaManager;
        this.sdpNegotiator = sdpNegotiator != null ? sdpNegotiator : new SdpNegotiator();
        this.sipClient = sipClient;

        // Register event listener to forward async MSML events to the Application Server
        this.mediaEngine.addEventListener(this::handleMediaEvent);
    }

    /**
     * Handles mid-dialog MSML commands sent via SIP INFO (RFC 2976 / RFC 6086 / RFC 5707 Section 2).
     */
    @OnInfo
    public Mono<SipResponse> onInfo(SipRequest request,
                                    @SipCallId String callId,
                                    @Nullable @SipBody String body,
                                    @Nullable @SipHeader("Content-Type") String contentType) {
        LOG.debug("Received SIP INFO on Call-ID: {} with Content-Type: {}", callId, contentType);

        if (body == null || body.isBlank() || (!isMsmlPayload(contentType, body))) {
            return Mono.just(request.createResponse(415, "Unsupported Media Type"));
        }

        recordDialogState(callId, request, null);

        try {
            MsmlDocument doc = parser.parse(body);

            if (doc.isCommand()) {
                List<MsmlResult> results = new ArrayList<>();
                for (MsmlCommand cmd : doc.commands()) {
                    results.add(executeCommand(cmd, callId));
                }

                MsmlDocument resultDoc = MsmlDocument.ofResults(results);
                String resultXml = MsmlSerializer.serialize(resultDoc);

                SipResponse response = request.createResponse(200, "OK");
                response.getHeaders().setContentType(MsmlDocument.CONTENT_TYPE);
                response.setBody(resultXml);
                recordDialogState(callId, request, response);
                return Mono.just(response);
            }

            // Results or events received from client: acknowledge with 200 OK
            return Mono.just(request.createResponse(200, "OK"));

        } catch (MsmlParseException e) {
            LOG.warn("Failed parsing MSML in INFO for Call-ID {}: {}", callId, e.getMessage());
            MsmlDocument errorDoc = MsmlBuilder.resultError(400, "Bad MSML: " + e.getMessage()).build();
            SipResponse response = request.createResponse(200, "OK");
            response.getHeaders().setContentType(MsmlDocument.CONTENT_TYPE);
            response.setBody(MsmlSerializer.serialize(errorDoc));
            return Mono.just(response);
        } catch (Exception e) {
            LOG.error("Unexpected error executing MSML on Call-ID {}: {}", callId, e.getMessage(), e);
            MsmlDocument errorDoc = MsmlBuilder.resultError(500, "Server Error: " + e.getMessage()).build();
            SipResponse response = request.createResponse(200, "OK");
            response.getHeaders().setContentType(MsmlDocument.CONTENT_TYPE);
            response.setBody(MsmlSerializer.serialize(errorDoc));
            return Mono.just(response);
        }
    }

    /**
     * Handles initial SIP INVITE establishing the media stream and optional initial MSML dialog.
     */
    @OnInvite
    public Mono<SipResponse> onInvite(SipRequest request,
                                      @SipCallId String callId,
                                      @Nullable @SipBody String body,
                                      @Nullable @SipHeader("Content-Type") String contentType) {
        String user = request.getUri() != null ? request.getUri().getUser() : null;
        boolean isMsmlEndpoint = user != null && (user.equalsIgnoreCase("msml") || user.equalsIgnoreCase("ms"));

        if (!isMsmlEndpoint && !isMsmlPayload(contentType, body)) {
            // Not addressed to MSML service
            return Mono.empty();
        }

        LOG.info("MSML server processing INVITE for Call-ID: {} (URI: {})", callId, request.getUri());

        try {
            RtpMediaSession session = rtpMediaManager.getOrCreateSession(callId);
            String sdpPart = extractSdpPart(body);
            String answerSdp;

            if (sdpPart != null) {
                SdpMessage parsedOffer = sdpNegotiator.parse(sdpPart);
                answerSdp = sdpNegotiator.createAnswer(parsedOffer, session.getLocalPort());
                configureSessionFromSdp(session, parsedOffer, answerSdp);
            } else {
                answerSdp = sdpNegotiator.createOffer(session.getLocalPort());
            }

            SipResponse response = request.createResponse(200, "OK");
            response.getHeaders().setContentType("application/sdp");
            response.setBody(answerSdp);
            recordDialogState(callId, request, response);

            // If MSML document was supplied in body, parse and execute initial command
            if (body != null && body.contains("<msml")) {
                int msmlStart = body.indexOf("<msml");
                int msmlEnd = body.indexOf("</msml>");
                if (msmlStart >= 0 && msmlEnd > msmlStart) {
                    String msmlXml = body.substring(msmlStart, msmlEnd + 7);
                    try {
                        MsmlDocument doc = parser.parse(msmlXml);
                        for (MsmlCommand cmd : doc.commands()) {
                            executeCommand(cmd, callId);
                        }
                    } catch (Exception e) {
                        LOG.warn("Failed executing initial MSML command in INVITE: {}", e.getMessage());
                    }
                }
            }

            return Mono.just(response);

        } catch (IOException e) {
            LOG.error("Failed creating RTP session for Call-ID: {}", callId, e);
            return Mono.just(request.createResponse(500, "Internal Server Error"));
        }
    }

    /**
     * Handles SIP BYE releasing all media, active dialogs, and conference memberships for the call.
     */
    @OnBye
    public Mono<SipResponse> onBye(SipRequest request, @SipCallId String callId) {
        LOG.info("MSML server received BYE for Call-ID: {}", callId);
        CallDialogState state = callDialogs.remove(callId);
        if (state != null) {
            for (String dlgId : state.dialogIds) {
                dialogToCallId.remove(dlgId);
                mediaEngine.stopDialog(dlgId);
            }
        }
        mediaEngine.disconnectConnection(callId);
        rtpMediaManager.terminateSession(callId);
        return Mono.just(request.createResponse(200, "OK"));
    }

    private MsmlResult executeCommand(MsmlCommand cmd, String callId) {
        return switch (cmd) {
            case MsmlCommand.DialogStart ds -> {
                String resolvedId = (ds.id() != null && !ds.id().isBlank())
                        ? ds.id()
                        : "dlg-" + UUID.randomUUID().toString().substring(0, 8);
                MsmlCommand.DialogStart withId = new MsmlCommand.DialogStart(
                        resolvedId, ds.target(), ds.type(), ds.momlDialog(), ds.vxmlUrl(), ds.inlineVxml());

                RtpMediaSession session = rtpMediaManager.findSession(callId)
                        .orElseGet(() -> rtpMediaManager.findSession(ds.target().id()).orElse(null));

                dialogToCallId.put(resolvedId, callId);
                CallDialogState state = callDialogs.get(callId);
                if (state != null) {
                    state.dialogIds.add(resolvedId);
                }

                mediaEngine.executeDialog(withId, session);
                yield MsmlResult.ok(resolvedId);
            }
            case MsmlCommand.DialogEnd de -> {
                if (de.id() != null) {
                    dialogToCallId.remove(de.id());
                    mediaEngine.stopDialog(de.id());
                }
                yield MsmlResult.ok(de.id());
            }
            case MsmlCommand.CreateConference cc -> mediaEngine.createConference(cc);
            case MsmlCommand.ModifyConference mc -> mediaEngine.modifyConference(mc);
            case MsmlCommand.DestroyConference dc -> mediaEngine.destroyConference(dc);
            case MsmlCommand.Join j -> mediaEngine.join(j);
            case MsmlCommand.Unjoin uj -> mediaEngine.unjoin(uj);
            case MsmlCommand.Audit a -> mediaEngine.audit(a);
        };
    }

    private void handleMediaEvent(MsmlEvent event) {
        LOG.debug("MSML engine event: {} for target id: {}", event.name(), event.id());
        if (sipClient == null || event.id() == null) {
            return;
        }

        String callId = dialogToCallId.get(event.id());
        if (callId == null) {
            callId = callDialogs.containsKey(event.id()) ? event.id() : null;
        }
        if (MsmlEvent.DIALOG_EXIT.equals(event.name())) {
            dialogToCallId.remove(event.id());
            if (callId != null) {
                CallDialogState st = callDialogs.get(callId);
                if (st != null) {
                    st.dialogIds.remove(event.id());
                }
            }
        }
        if (callId == null) {
            return;
        }

        CallDialogState state = callDialogs.get(callId);
        if (state == null || state.remoteAddress == null) {
            return;
        }

        String eventXml = MsmlSerializer.serialize(event);
        String targetUri = state.remoteContact != null
                ? state.remoteContact
                : "sip:client@" + state.remoteAddress.getHostString() + ":" + state.remoteAddress.getPort();
        String localHost = sdpNegotiator.getLocalAddress();
        String branch = "z9hG4bK-msml-" + UUID.randomUUID().toString().substring(0, 8);
        String fromHeader = state.localParty != null ? state.localParty : "<sip:msml@" + localHost + ">;tag=" + state.fallbackLocalTag;
        String toHeader = state.remoteParty != null ? state.remoteParty : "<" + targetUri + ">";

        SipRequest infoReq = SipRequest.builder(SipMethod.INFO, targetUri)
                .via("SIP/2.0/UDP " + localHost + ":5060;branch=" + branch + ";rport")
                .from(fromHeader)
                .to(toHeader)
                .callId(callId)
                .cseq(state.cseq.incrementAndGet(), SipMethod.INFO)
                .header("Max-Forwards", "70")
                .contentType(MsmlDocument.CONTENT_TYPE)
                .body(eventXml)
                .build();

        sipClient.send(infoReq, state.remoteAddress).subscribe(
                resp -> LOG.debug("Delivered MSML event {} to {}", event.name(), state.remoteAddress),
                err -> LOG.debug("Could not deliver MSML event to {}: {}", state.remoteAddress, err.getMessage())
        );
    }

    private void recordDialogState(String callId, SipRequest request, @Nullable SipResponse response) {
        if (callId == null || callId.isBlank()) {
            return;
        }
        CallDialogState state = callDialogs.computeIfAbsent(callId, k -> new CallDialogState());
        if (request.getRemoteAddress() != null) {
            state.remoteAddress = request.getRemoteAddress();
        }
        if (request.getFrom() != null && !request.getFrom().isBlank()) {
            state.remoteParty = request.getFrom();
        }
        String contact = request.getHeaders().getContact();
        if (contact != null && !contact.isBlank()) {
            state.remoteContact = unwrapUri(contact);
        }
        if (response != null && response.getTo() != null && !response.getTo().isBlank()) {
            state.localParty = response.getTo();
        } else if (state.localParty == null && request.getTo() != null && !request.getTo().isBlank()) {
            state.localParty = request.getTo();
        }
    }

    private void configureSessionFromSdp(RtpMediaSession session, SdpMessage offer, String answerSdp) {
        SdpMessage.MediaDescription audioOffer = offer.findFirstAudioMedia();
        if (audioOffer != null && audioOffer.getPort() > 0) {
            String remoteIp = extractIpFromConnection(offer.getEffectiveConnection(audioOffer));
            if (remoteIp != null) {
                session.setRemoteAddress(new InetSocketAddress(remoteIp, audioOffer.getPort()));
            }
        }
        try {
            SdpMessage parsedAnswer = sdpNegotiator.parse(answerSdp);
            SdpMessage.MediaDescription audioAnswer = parsedAnswer.findFirstAudioMedia();
            if (audioAnswer != null && audioAnswer.getPort() > 0 && !audioAnswer.getFormats().isEmpty()) {
                int pt = Integer.parseInt(audioAnswer.getFormats().getFirst());
                CODEC_REGISTRY.createByPayloadType(pt).ifPresent(session::setCodec);
            }
        } catch (Exception e) {
            LOG.debug("Could not apply negotiated codec from SDP answer: {}", e.getMessage());
        }
    }

    private static String extractSdpPart(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        int vIdx = body.indexOf("v=0");
        if (vIdx < 0) {
            return null;
        }
        String candidate = body.substring(vIdx);
        // Stop at MIME boundary or embedded MSML block if multipart
        int boundaryIdx = candidate.indexOf("\r\n--");
        if (boundaryIdx < 0) {
            boundaryIdx = candidate.indexOf("\n--");
        }
        int msmlIdx = candidate.indexOf("<msml");
        int end = candidate.length();
        if (boundaryIdx > 0 && boundaryIdx < end) end = boundaryIdx;
        if (msmlIdx > 0 && msmlIdx < end) end = msmlIdx;
        return candidate.substring(0, end).trim();
    }

    private static String extractIpFromConnection(String conn) {
        if (conn == null || conn.isBlank()) {
            return null;
        }
        String[] parts = conn.trim().split("\\s+");
        if (parts.length >= 3) {
            String addr = parts[2];
            int slash = addr.indexOf('/');
            return slash > 0 ? addr.substring(0, slash) : addr;
        }
        return null;
    }

    private static String unwrapUri(String headerValue) {
        int lt = headerValue.indexOf('<');
        int gt = headerValue.indexOf('>');
        if (lt >= 0 && gt > lt) {
            return headerValue.substring(lt + 1, gt).trim();
        }
        int semi = headerValue.indexOf(';');
        return (semi > 0 ? headerValue.substring(0, semi) : headerValue).trim();
    }

    private static boolean isMsmlPayload(String contentType, String body) {
        if (contentType != null && contentType.toLowerCase().contains("msml")) {
            return true;
        }
        return body != null && body.trim().startsWith("<msml");
    }

    private static final class CallDialogState {
        volatile InetSocketAddress remoteAddress;
        volatile String remoteParty;
        volatile String localParty;
        volatile String remoteContact;
        final String fallbackLocalTag = UUID.randomUUID().toString().substring(0, 8);
        final AtomicLong cseq = new AtomicLong(100);
        final Set<String> dialogIds = ConcurrentHashMap.newKeySet();
    }
}
